/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import org.restlet.Message;
import org.restlet.representation.BufferingRepresentation;
import org.restlet.representation.Representation;

/**
 * Signs and verifies webhooks per <a href="https://www.standardwebhooks.com/">Standard Webhooks</a>
 * with symmetric signatures ({@code v1}, HMAC-SHA256). A webhook carries three headers:
 *
 * <ul>
 *   <li>{@value #HEADER_ID}: the unique identifier of the message, the same across retries;
 *   <li>{@value #HEADER_TIMESTAMP}: the time of the attempt, in seconds since the epoch;
 *   <li>{@value #HEADER_SIGNATURE}: a space-separated list of signatures, each {@code v1,<base64>},
 *       of the HMAC-SHA256 of {@code id.timestamp.body} computed over the raw bytes of the body.
 * </ul>
 *
 * <p>Secrets are given in their serialized form, base64 prefixed with {@value #SECRET_PREFIX} (the
 * prefix is optional), and several can be given for a rotation: the signer signs with each of them,
 * and the verifier accepts a webhook if any of its {@code v1} signatures matches any of them.
 * Signatures of other versions, such as asymmetric {@code v2a} ones, are ignored. Signatures are
 * compared in constant time, and a timestamp further than the tolerance (5 minutes by default) from
 * the current time, in either direction, is refused against replays. Deduplicating messages by
 * their identifier is left to the application.
 *
 * <p>Instances are immutable apart from their tolerance and clock, and safe for concurrent use.
 *
 * @see StandardWebhooksFilter
 */
public class StandardWebhooks {

    /** The name of the header of the message identifier. */
    public static final String HEADER_ID = "webhook-id";

    /** The name of the header of the signatures. */
    public static final String HEADER_SIGNATURE = "webhook-signature";

    /** The name of the header of the timestamp, in seconds since the epoch. */
    public static final String HEADER_TIMESTAMP = "webhook-timestamp";

    /** The prefix of serialized secrets. */
    public static final String SECRET_PREFIX = "whsec_";

    /** The identifier of symmetric signatures. */
    public static final String SIGNATURE_VERSION = "v1";

    /** The default tolerance of timestamps: 5 minutes. */
    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(5);

    /** The longest timestamp accepted, in digits: enough for any time in seconds. */
    private static final int MAX_TIMESTAMP_DIGITS = 18;

    /**
     * Decodes a serialized secret: the base64 key, optionally prefixed with {@value
     * #SECRET_PREFIX}.
     *
     * @param secret The serialized secret.
     * @return The raw key.
     * @throws IllegalArgumentException If the secret is null, empty or not valid base64.
     */
    public static byte[] decodeSecret(String secret) {
        if (secret == null) {
            throw new IllegalArgumentException("The webhook secret is missing");
        }

        String encoded =
                secret.startsWith(SECRET_PREFIX)
                        ? secret.substring(SECRET_PREFIX.length())
                        : secret;
        byte[] result;
        try {
            result = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The webhook secret is not valid base64", e);
        }

        if (result.length == 0) {
            throw new IllegalArgumentException("The webhook secret is empty");
        }
        return result;
    }

    /**
     * Returns the bytes of the entity of a message, which is buffered so that it can still be read
     * or sent afterwards.
     *
     * @param message The message.
     * @param maxSize The max number of bytes to read, or -1 for no limit.
     * @return The bytes of the entity, empty without entity.
     * @throws IOException If the entity can't be read.
     * @throws EntityTooLargeException If the entity is larger than the max size.
     */
    static byte[] bufferEntity(Message message, long maxSize) throws IOException {
        Representation entity = message.getEntity();
        if ((entity == null) || !entity.isAvailable()) {
            return new byte[0];
        }

        if ((maxSize >= 0) && (entity.getSize() > maxSize)) {
            throw new EntityTooLargeException(maxSize);
        }

        byte[] result;
        try (InputStream in = entity.getStream()) {
            result = (in == null) ? new byte[0] : read(in, maxSize);
        }
        message.setEntity(new BufferedEntity(entity, result));
        return result;
    }

    /**
     * Reads a stream to its end.
     *
     * @param in The stream.
     * @param maxSize The max number of bytes to read, or -1 for no limit.
     * @return The bytes read.
     * @throws IOException If the stream can't be read.
     * @throws EntityTooLargeException If the stream is longer than the max size.
     */
    private static byte[] read(InputStream in, long maxSize) throws IOException {
        if (maxSize < 0) {
            return in.readAllBytes();
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int count;
        while ((count = in.read(buffer)) != -1) {
            total += count;
            if (total > maxSize) {
                throw new EntityTooLargeException(maxSize);
            }
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }

    /** The raw keys, in the order of the secrets. */
    private final List<byte[]> keys;

    /** The clock giving the current time. */
    private volatile Clock clock = Clock.systemUTC();

    /** The max distance between a timestamp and the current time. */
    private volatile Duration tolerance = DEFAULT_TOLERANCE;

    /**
     * Constructor.
     *
     * @param secrets The serialized secrets, at least one: base64, optionally prefixed with {@value
     *     #SECRET_PREFIX}. The signer signs with each of them, the verifier accepts any of them.
     * @throws IllegalArgumentException If no secret is given, or one isn't valid.
     */
    public StandardWebhooks(String... secrets) {
        this(List.of(Objects.requireNonNull(secrets, "secrets")));
    }

    /**
     * Constructor.
     *
     * @param secrets The serialized secrets, at least one: base64, optionally prefixed with {@value
     *     #SECRET_PREFIX}. The signer signs with each of them, the verifier accepts any of them.
     * @throws IllegalArgumentException If no secret is given, or one isn't valid.
     */
    public StandardWebhooks(List<String> secrets) {
        if ((secrets == null) || secrets.isEmpty()) {
            throw new IllegalArgumentException("At least one webhook secret is needed");
        }

        List<byte[]> decoded = new ArrayList<>(secrets.size());
        for (String secret : secrets) {
            decoded.add(decodeSecret(secret));
        }
        this.keys = List.copyOf(decoded);
    }

    /**
     * Returns the HMAC-SHA256 of the signed content of a message.
     *
     * @param key The raw key.
     * @param id The message identifier.
     * @param timestamp The timestamp, as sent.
     * @param payload The raw body.
     * @return The HMAC.
     */
    private static byte[] hmac(byte[] key, String id, String timestamp, byte[] payload) {
        byte[] prefix = (id + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] content = new byte[prefix.length + payload.length];
        System.arraycopy(prefix, 0, content, 0, prefix.length);
        System.arraycopy(payload, 0, content, prefix.length, payload.length);
        return DigestUtils.toHMacSha256(content, key);
    }

    /**
     * Returns the clock giving the current time, against which timestamps are produced and checked.
     *
     * @return The clock.
     */
    public Clock getClock() {
        return clock;
    }

    /**
     * Returns the max distance between the timestamp of a webhook and the current time, in either
     * direction. Defaults to {@link #DEFAULT_TOLERANCE}.
     *
     * @return The tolerance.
     */
    public Duration getTolerance() {
        return tolerance;
    }

    /**
     * Sets the clock giving the current time.
     *
     * @param clock The clock.
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Sets the max distance between the timestamp of a webhook and the current time.
     *
     * @param tolerance The tolerance, zero or positive.
     */
    public void setTolerance(Duration tolerance) {
        if ((tolerance == null) || tolerance.isNegative()) {
            throw new IllegalArgumentException("The tolerance must be zero or positive");
        }
        this.tolerance = tolerance;
    }

    /**
     * Signs a webhook, with each secret.
     *
     * @param id The message identifier.
     * @param timestamp The timestamp, in seconds since the epoch.
     * @param payload The raw body.
     * @return The value of the {@value #HEADER_SIGNATURE} header: one {@code v1,<base64>} signature
     *     per secret, separated by spaces.
     */
    public String sign(String id, long timestamp, byte[] payload) {
        checkId(id);
        Objects.requireNonNull(payload, "payload");
        StringBuilder result = new StringBuilder();
        for (byte[] key : keys) {
            if (!result.isEmpty()) {
                result.append(' ');
            }
            result.append(SIGNATURE_VERSION)
                    .append(',')
                    .append(
                            Base64.getEncoder()
                                    .encodeToString(
                                            hmac(key, id, Long.toString(timestamp), payload)));
        }
        return result.toString();
    }

    /**
     * Signs a webhook message, such as a delivery request, setting its three headers. Its entity is
     * buffered, so that the bytes sent are the ones signed.
     *
     * @param message The message to sign.
     * @param id The message identifier, the same across the retries of a delivery.
     * @param timestamp The time of the attempt, truncated to seconds.
     * @throws IOException If the entity can't be read.
     */
    public void sign(Message message, String id, Instant timestamp) throws IOException {
        checkId(id);
        long seconds = timestamp.getEpochSecond();
        String signature = sign(id, seconds, bufferEntity(message, -1));
        message.getHeaders().set(HEADER_ID, id, true);
        message.getHeaders().set(HEADER_TIMESTAMP, Long.toString(seconds), true);
        message.getHeaders().set(HEADER_SIGNATURE, signature, true);
    }

    /**
     * Signs a webhook message with the current time of the clock.
     *
     * @param message The message to sign.
     * @param id The message identifier, the same across the retries of a delivery.
     * @throws IOException If the entity can't be read.
     * @see #sign(Message, String, Instant)
     */
    public void sign(Message message, String id) throws IOException {
        sign(message, id, getClock().instant());
    }

    /**
     * Verifies a webhook.
     *
     * @param id The value of the {@value #HEADER_ID} header.
     * @param timestamp The value of the {@value #HEADER_TIMESTAMP} header.
     * @param signatures The value of the {@value #HEADER_SIGNATURE} header.
     * @param payload The raw body.
     * @throws WebhookVerificationException If a header is missing or malformed, the timestamp is
     *     outside the tolerance, or no {@code v1} signature matches a secret.
     */
    public void verify(String id, String timestamp, String signatures, byte[] payload)
            throws WebhookVerificationException {
        checkHeaders(id, timestamp, signatures);
        Objects.requireNonNull(payload, "payload");
        checkTimestamp(timestamp);

        List<byte[]> received = new ArrayList<>();
        for (String signature : signatures.trim().split(" +")) {
            int comma = signature.indexOf(',');
            if ((comma > 0) && SIGNATURE_VERSION.equals(signature.substring(0, comma))) {
                try {
                    received.add(Base64.getDecoder().decode(signature.substring(comma + 1)));
                } catch (IllegalArgumentException _) {
                    // Not a signature of this scheme: ignored like those of other versions.
                }
            }
        }

        if (received.isEmpty()) {
            throw new WebhookVerificationException("No " + SIGNATURE_VERSION + " signature found");
        }

        boolean matched = false;
        for (byte[] key : keys) {
            byte[] expected = hmac(key, id, timestamp, payload);
            for (byte[] signature : received) {
                // Every comparison runs, so that the time taken doesn't tell which one matched.
                matched |= MessageDigest.isEqual(expected, signature);
            }
        }

        if (!matched) {
            throw new WebhookVerificationException("No matching signature found");
        }
    }

    /**
     * Verifies a webhook message, such as a received request. Its entity is buffered, so that it
     * can still be read afterwards.
     *
     * @param message The message to verify.
     * @throws WebhookVerificationException If a header is missing or malformed, the timestamp is
     *     outside the tolerance, or no {@code v1} signature matches a secret.
     * @throws IOException If the entity can't be read.
     */
    public void verify(Message message) throws WebhookVerificationException, IOException {
        verify(message, -1);
    }

    /**
     * Verifies a webhook message, reading at most a number of bytes of its entity.
     *
     * @param message The message to verify.
     * @param maxSize The max size of the entity, or -1 for no limit.
     * @throws WebhookVerificationException If a header is missing or malformed, the timestamp is
     *     outside the tolerance, or no {@code v1} signature matches a secret.
     * @throws EntityTooLargeException If the entity is larger than the max size.
     * @throws IOException If the entity can't be read.
     */
    void verify(Message message, long maxSize) throws WebhookVerificationException, IOException {
        String id = message.getHeaders().getFirstValue(HEADER_ID, true);
        String timestamp = message.getHeaders().getFirstValue(HEADER_TIMESTAMP, true);
        String signatures = message.getHeaders().getFirstValue(HEADER_SIGNATURE, true);
        // A message without the headers, or out of time, is refused before its entity is read.
        checkHeaders(id, timestamp, signatures);
        checkTimestamp(timestamp);
        verify(id, timestamp, signatures, bufferEntity(message, maxSize));
    }

    /**
     * Checks that the three headers of a webhook are present.
     *
     * @param id The value of the identifier header.
     * @param timestamp The value of the timestamp header.
     * @param signatures The value of the signature header.
     * @throws WebhookVerificationException If one is missing or empty.
     */
    private static void checkHeaders(String id, String timestamp, String signatures)
            throws WebhookVerificationException {
        if ((id == null) || id.isEmpty()) {
            throw new WebhookVerificationException("Missing " + HEADER_ID + " header");
        }
        if ((timestamp == null) || timestamp.isEmpty()) {
            throw new WebhookVerificationException("Missing " + HEADER_TIMESTAMP + " header");
        }
        if ((signatures == null) || signatures.isBlank()) {
            throw new WebhookVerificationException("Missing " + HEADER_SIGNATURE + " header");
        }
    }

    /**
     * Checks a message identifier given to sign: the receivers split the signed content on its
     * dots, but the identifier itself isn't restricted beyond being present.
     *
     * @param id The message identifier.
     */
    private static void checkId(String id) {
        if ((id == null) || id.isEmpty()) {
            throw new IllegalArgumentException("The webhook message identifier is missing");
        }
    }

    /**
     * Checks that a timestamp is a number of seconds within the tolerance of the current time.
     *
     * @param timestamp The value of the timestamp header.
     * @throws WebhookVerificationException If it is malformed or outside the tolerance.
     */
    private void checkTimestamp(String timestamp) throws WebhookVerificationException {
        if (timestamp.length() > MAX_TIMESTAMP_DIGITS
                || !timestamp.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new WebhookVerificationException("Invalid " + HEADER_TIMESTAMP + " header");
        }

        long seconds = Long.parseLong(timestamp);
        long now = getClock().instant().getEpochSecond();
        long toleranceSeconds = getTolerance().toSeconds();
        // Both have at most 18 digits, so their difference can't overflow, whatever the tolerance.
        if (now - seconds > toleranceSeconds) {
            throw new WebhookVerificationException("Message timestamp too old");
        }
        if (seconds - now > toleranceSeconds) {
            throw new WebhookVerificationException("Message timestamp too new");
        }
    }

    /** Thrown when an entity is larger than the size allowed to verify it. */
    static final class EntityTooLargeException extends IOException {

        private static final long serialVersionUID = 1L;

        EntityTooLargeException(long maxSize) {
            super("The entity is larger than " + maxSize + " bytes");
        }
    }

    /** An entity whose bytes were read, which can then be read or written again. */
    private static final class BufferedEntity extends BufferingRepresentation {

        BufferedEntity(Representation entity, byte[] bytes) {
            super(entity);
            setBuffer(bytes);
            setBuffered(true);
        }
    }
}
