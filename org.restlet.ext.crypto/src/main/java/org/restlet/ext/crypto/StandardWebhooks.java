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
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.NamedParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.restlet.Message;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Status;
import org.restlet.representation.BufferingRepresentation;
import org.restlet.representation.Representation;

/**
 * Signs and verifies webhooks per <a href="https://www.standardwebhooks.com/">Standard
 * Webhooks</a>, with symmetric signatures ({@code v1}, HMAC-SHA256) and asymmetric ones ({@code
 * v2a}, ed25519), and answers and checks the challenges of its endpoint verification extension. A
 * webhook carries three headers:
 *
 * <ul>
 *   <li>{@value #HEADER_ID}: the unique identifier of the message, the same across retries;
 *   <li>{@value #HEADER_TIMESTAMP}: the time of the attempt, in seconds since the epoch;
 *   <li>{@value #HEADER_SIGNATURE}: a space-separated list of signatures: {@code v1,<base64>}, the
 *       HMAC-SHA256 of {@code id.timestamp.body}, or {@code v2a,<base64>}, the ed25519 signature of
 *       the SHA-256 of {@code endpointId.id.timestamp.body}, both computed over the raw bytes of
 *       the body.
 * </ul>
 *
 * <p>Keys are given in their serialized form, base64 with a prefix telling their kind:
 *
 * <ul>
 *   <li>{@value #SECRET_PREFIX}: a symmetric secret, which signs and verifies {@code v1}
 *       signatures. The prefix is optional: a key without prefix is a symmetric secret;
 *   <li>{@value #SECRET_KEY_PREFIX}: an ed25519 private key, which signs {@code v2a} signatures and
 *       verifies them with its public key: its 32-byte seed, or 64 bytes, the seed followed by the
 *       public key, as libsodium and Go store it;
 *   <li>{@value #PUBLIC_KEY_PREFIX}: an ed25519 public key (32 bytes), which only verifies {@code
 *       v2a} signatures.
 * </ul>
 *
 * <p>Asymmetric keys need the identifier of the endpoint the webhooks are sent to, which the {@code
 * v2a} signatures cover so that a key pair can be shared by several endpoints: create such an
 * instance with {@link #forEndpoint(String, String...)}. The endpoint identifier is never read from
 * the request.
 *
 * <p>Several keys can be given, of either kind, for a rotation: the signer signs with each of those
 * that can sign, and the verifier accepts a webhook if any of its signatures verifies with any of
 * them. List the newest key first: it is the one that answers endpoint verification challenges.
 * Signatures of other versions, such as the deprecated {@code v1a}, are ignored, and so are the
 * {@code v2a} signatures past the first four distinct well-formed ones. Symmetric signatures are
 * compared in constant time, and a timestamp further than the tolerance (5 minutes by default) from
 * the current time, in either direction, is refused against replays. Deduplicating messages by
 * their identifier is left to the application.
 *
 * <p>Endpoint verification: a producer sends a dedicated signed POST carrying a random {@value
 * #HEADER_CHALLENGE} header ({@link #signChallenge(Message, String)}), which is not a webhook. The
 * endpoint answers with a {@value #HEADER_CHALLENGE_RESPONSE} header ({@link
 * #answerChallenge(Request, Response)}), an HMAC-SHA256 of the challenge under a key derived from
 * its own key, so that it can only pass the checks of its own registration. The producer then
 * checks it ({@link #verifyChallengeResponse(String, Response)}).
 *
 * <p>Instances are immutable apart from their tolerance and clock, and safe for concurrent use.
 *
 * @see StandardWebhooksFilter
 */
public class StandardWebhooks {

    /** The name of the header of the endpoint verification challenge. */
    public static final String HEADER_CHALLENGE = "webhook-challenge";

    /** The name of the header of the answer to an endpoint verification challenge. */
    public static final String HEADER_CHALLENGE_RESPONSE = "webhook-challenge-response";

    /** The name of the header of the message identifier. */
    public static final String HEADER_ID = "webhook-id";

    /** The name of the header of the signatures. */
    public static final String HEADER_SIGNATURE = "webhook-signature";

    /** The name of the header of the timestamp, in seconds since the epoch. */
    public static final String HEADER_TIMESTAMP = "webhook-timestamp";

    /** The prefix of serialized ed25519 public keys. */
    public static final String PUBLIC_KEY_PREFIX = "whpk_";

    /** The prefix of serialized ed25519 private keys. */
    public static final String SECRET_KEY_PREFIX = "whsk_";

    /** The prefix of serialized secrets. */
    public static final String SECRET_PREFIX = "whsec_";

    /** The identifier of asymmetric (ed25519) signatures. */
    public static final String ASYMMETRIC_SIGNATURE_VERSION = "v2a";

    /** The identifier of symmetric signatures. */
    public static final String SIGNATURE_VERSION = "v1";

    /** The default tolerance of timestamps: 5 minutes. */
    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(5);

    /** The label deriving the key of the endpoint verification answers. */
    private static final byte[] CHALLENGE_LABEL = "wev-v1".getBytes(StandardCharsets.US_ASCII);

    /** The number of random bytes of a challenge. */
    private static final int CHALLENGE_BYTES = 32;

    /** The size of ed25519 keys, private (seed) and public. */
    private static final int ED25519_KEY_BYTES = 32;

    /** The size of ed25519 signatures. */
    private static final int ED25519_SIGNATURE_BYTES = 64;

    /** The name of the ed25519 algorithm in the JCA. */
    private static final String ED25519 = "Ed25519";

    /** The DER prefix of a PKCS#8 ed25519 private key, followed by its 32-byte seed. */
    private static final byte[] PKCS8_PREFIX =
            HexFormat.of().parseHex("302e020100300506032b657004220420");

    /** The DER prefix of an X.509 ed25519 public key, followed by its 32 bytes. */
    private static final byte[] X509_PREFIX = HexFormat.of().parseHex("302a300506032b6570032100");

    /** The longest timestamp accepted, in digits: enough for any time in seconds. */
    private static final int MAX_TIMESTAMP_DIGITS = 18;

    /**
     * The most asymmetric signatures of a webhook checked: each costs an ed25519 verification per
     * key, so that a forged header listing many can't cost much CPU before it is refused.
     */
    private static final int MAX_ASYMMETRIC_SIGNATURES = 4;

    /** The source of the challenges. */
    private static final SecureRandom RANDOM = new SecureRandom();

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
        byte[] result = decodeBase64(encoded, "secret");
        if (result.length == 0) {
            throw new IllegalArgumentException("The webhook secret is empty");
        }
        return result;
    }

    /**
     * Returns a verifier, and signer when it holds a private key, of the webhooks of an endpoint.
     *
     * @param endpointId The identifier of the endpoint, chosen by the producer and shared with the
     *     consumer, covered by the asymmetric signatures. It can't be empty or contain a dot.
     * @param keys The serialized keys, at least one, prefixed with {@value #SECRET_PREFIX} (or
     *     without prefix), {@value #SECRET_KEY_PREFIX} or {@value #PUBLIC_KEY_PREFIX}, the newest
     *     first, as it answers endpoint verification challenges.
     * @return The instance.
     * @throws IllegalArgumentException If the endpoint identifier isn't valid, no key is given, or
     *     one isn't valid.
     * @throws IllegalStateException If the Ed25519 provider can't derive the public key of a
     *     {@value #SECRET_KEY_PREFIX} key.
     */
    public static StandardWebhooks forEndpoint(String endpointId, String... keys) {
        return forEndpoint(endpointId, List.of(Objects.requireNonNull(keys, "keys")));
    }

    /**
     * Returns a verifier, and signer when it holds a private key, of the webhooks of an endpoint.
     *
     * @param endpointId The identifier of the endpoint, chosen by the producer and shared with the
     *     consumer, covered by the asymmetric signatures. It can't be empty or contain a dot.
     * @param keys The serialized keys, at least one, prefixed with {@value #SECRET_PREFIX} (or
     *     without prefix), {@value #SECRET_KEY_PREFIX} or {@value #PUBLIC_KEY_PREFIX}, the newest
     *     first, as it answers endpoint verification challenges.
     * @return The instance.
     * @throws IllegalArgumentException If the endpoint identifier isn't valid, no key is given, or
     *     one isn't valid.
     * @throws IllegalStateException If the Ed25519 provider can't derive the public key of a
     *     {@value #SECRET_KEY_PREFIX} key.
     */
    public static StandardWebhooks forEndpoint(String endpointId, List<String> keys) {
        if ((endpointId == null) || endpointId.isEmpty() || (endpointId.indexOf('.') >= 0)) {
            throw new IllegalArgumentException(
                    "The webhook endpoint identifier must be present and without dot");
        }
        return new StandardWebhooks(endpointId, keys);
    }

    /**
     * Returns a new endpoint verification challenge: 32 bytes from a CSPRNG, base64 encoded.
     *
     * @return The challenge.
     */
    public static String newChallenge() {
        byte[] bytes = new byte[CHALLENGE_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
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
     * Decodes base64.
     *
     * @param encoded The base64 text.
     * @param what What is decoded, for the error message.
     * @return The bytes.
     * @throws IllegalArgumentException If the text isn't valid base64.
     */
    private static byte[] decodeBase64(String encoded, String what) {
        try {
            return Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The webhook " + what + " is not valid base64", e);
        }
    }

    /**
     * Decodes a serialized key of any kind.
     *
     * @param key The serialized key.
     * @return The key.
     */
    private static Key decodeKey(String key) {
        if ((key != null) && key.startsWith(SECRET_KEY_PREFIX)) {
            return AsymmetricKey.ofPrivate(
                    decodeBase64(key.substring(SECRET_KEY_PREFIX.length()), "private key"));
        }
        if ((key != null) && key.startsWith(PUBLIC_KEY_PREFIX)) {
            return AsymmetricKey.ofPublic(
                    decodeBase64(key.substring(PUBLIC_KEY_PREFIX.length()), "public key"));
        }
        return new SymmetricKey(decodeSecret(key));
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
        return DigestUtils.toHMacSha256(content(id + "." + timestamp + ".", payload), key);
    }

    /**
     * Returns the signed content of a message.
     *
     * @param prefix The prefix: the dot-separated fields before the body, with the last dot.
     * @param payload The raw body.
     * @return The prefix followed by the body.
     */
    private static byte[] content(String prefix, byte[] payload) {
        byte[] head = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] result = new byte[head.length + payload.length];
        System.arraycopy(head, 0, result, 0, head.length);
        System.arraycopy(payload, 0, result, head.length, payload.length);
        return result;
    }

    /**
     * Returns the SHA-256 of some bytes.
     *
     * @param content The bytes.
     * @return The hash.
     */
    private static byte[] sha256(byte[] content) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(content);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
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

    /** The identifier of the endpoint, or null when only symmetric keys are held. */
    private final String endpointId;

    /** The keys, in the order given. */
    private final List<Key> keys;

    /** The clock giving the current time. */
    private volatile Clock clock = Clock.systemUTC();

    /** The max distance between a timestamp and the current time. */
    private volatile Duration tolerance = DEFAULT_TOLERANCE;

    /**
     * Constructor, for symmetric secrets only: asymmetric keys need an endpoint identifier, given
     * to {@link #forEndpoint(String, String...)}.
     *
     * @param secrets The serialized secrets, at least one: base64, optionally prefixed with {@value
     *     #SECRET_PREFIX}. The signer signs with each of them, the verifier accepts any of them,
     *     and the first one answers endpoint verification challenges.
     * @throws IllegalArgumentException If no secret is given, or one isn't valid.
     */
    public StandardWebhooks(String... secrets) {
        this(List.of(Objects.requireNonNull(secrets, "secrets")));
    }

    /**
     * Constructor, for symmetric secrets only: asymmetric keys need an endpoint identifier, given
     * to {@link #forEndpoint(String, List)}.
     *
     * @param secrets The serialized secrets, at least one: base64, optionally prefixed with {@value
     *     #SECRET_PREFIX}. The signer signs with each of them, the verifier accepts any of them,
     *     and the first one answers endpoint verification challenges.
     * @throws IllegalArgumentException If no secret is given, or one isn't valid.
     */
    public StandardWebhooks(List<String> secrets) {
        this(null, secrets);
    }

    /**
     * Constructor.
     *
     * @param endpointId The checked endpoint identifier, or null.
     * @param keys The serialized keys.
     */
    private StandardWebhooks(String endpointId, List<String> keys) {
        if ((keys == null) || keys.isEmpty()) {
            throw new IllegalArgumentException("At least one webhook secret is needed");
        }

        List<Key> decoded = new ArrayList<>(keys.size());
        for (String key : keys) {
            Key result = decodeKey(key);
            if ((endpointId == null) && (result instanceof AsymmetricKey)) {
                throw new IllegalArgumentException(
                        "An asymmetric webhook key needs an endpoint identifier, given to"
                                + " forEndpoint()");
            }
            decoded.add(result);
        }
        this.endpointId = endpointId;
        this.keys = List.copyOf(decoded);
    }

    /**
     * Answers an endpoint verification challenge, when the request carries one: sets the {@value
     * #HEADER_CHALLENGE_RESPONSE} header and a 204 (No Content) status on the response, or a 400
     * (Bad Request) status when the challenge is empty. The request isn't verified, as the
     * extension allows: the answer is only of use to pass the verification of this endpoint, and a
     * challenge request is not a webhook, so its entity isn't read.
     *
     * @param request The received request.
     * @param response The response to answer with.
     * @return True if the request carried a challenge, which is then answered; false if it is to be
     *     handled as a webhook.
     */
    public boolean answerChallenge(Request request, Response response) {
        String challenge = request.getHeaders().getFirstValue(HEADER_CHALLENGE, true);
        if (challenge == null) {
            return false;
        }

        if (challenge.isEmpty()) {
            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
        } else {
            response.getHeaders()
                    .set(HEADER_CHALLENGE_RESPONSE, challengeResponse(challenge), true);
            response.setStatus(Status.SUCCESS_NO_CONTENT);
        }
        return true;
    }

    /**
     * Returns the answer to an endpoint verification challenge, the value of the {@value
     * #HEADER_CHALLENGE_RESPONSE} header, computed with the first key, taken as the newest.
     *
     * @param challenge The value of the {@value #HEADER_CHALLENGE} header, as received.
     * @return The answer: {@code v1,<base64>} for a symmetric key, {@code v2a,<base64>} for an
     *     asymmetric one.
     */
    public String challengeResponse(String challenge) {
        Objects.requireNonNull(challenge, "challenge");
        return challengeResponse(keys.get(0), challenge);
    }

    /**
     * Returns the answer to an endpoint verification challenge computed with a key.
     *
     * @param key The key.
     * @param challenge The challenge.
     * @return The answer.
     */
    private String challengeResponse(Key key, String challenge) {
        byte[] endpointKey;
        String version;
        if (key instanceof AsymmetricKey asymmetric) {
            // The raw public key followed by a dot and the endpoint identifier.
            endpointKey =
                    AsymmetricKey.concat(
                            asymmetric.rawPublicKey(),
                            ("." + endpointId).getBytes(StandardCharsets.UTF_8));
            version = ASYMMETRIC_SIGNATURE_VERSION;
        } else {
            endpointKey = ((SymmetricKey) key).secret();
            version = SIGNATURE_VERSION;
        }
        byte[] verificationKey = DigestUtils.toHMacSha256(CHALLENGE_LABEL, endpointKey);
        return version
                + ","
                + Base64.getEncoder()
                        .encodeToString(
                                DigestUtils.toHMacSha256(
                                        challenge.getBytes(StandardCharsets.UTF_8),
                                        verificationKey));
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
     * Returns the identifier of the endpoint covered by the asymmetric signatures.
     *
     * @return The endpoint identifier, or null when the instance was created without one.
     */
    public String getEndpointId() {
        return endpointId;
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
     * Signs a webhook, with each key that can sign: symmetric secrets and private keys.
     *
     * @param id The message identifier.
     * @param timestamp The timestamp, in seconds since the epoch.
     * @param payload The raw body.
     * @return The value of the {@value #HEADER_SIGNATURE} header: one {@code v1,<base64>} or {@code
     *     v2a,<base64>} signature per signing key, in the order of the keys, separated by spaces.
     * @throws IllegalStateException If no key can sign, as public keys only verify.
     */
    public String sign(String id, long timestamp, byte[] payload) {
        checkId(id);
        Objects.requireNonNull(payload, "payload");
        String time = Long.toString(timestamp);
        StringBuilder result = new StringBuilder();
        for (Key key : keys) {
            String signature = null;
            if (key instanceof SymmetricKey symmetric) {
                signature =
                        SIGNATURE_VERSION
                                + ","
                                + Base64.getEncoder()
                                        .encodeToString(
                                                hmac(symmetric.secret(), id, time, payload));
            } else if (((AsymmetricKey) key).privateKey() != null) {
                signature =
                        ASYMMETRIC_SIGNATURE_VERSION
                                + ","
                                + Base64.getEncoder()
                                        .encodeToString(
                                                ((AsymmetricKey) key)
                                                        .sign(asymmetricDigest(id, time, payload)));
            }

            if (signature != null) {
                if (!result.isEmpty()) {
                    result.append(' ');
                }
                result.append(signature);
            }
        }

        if (result.isEmpty()) {
            throw new IllegalStateException(
                    "No webhook key can sign: public keys only verify signatures");
        }
        return result.toString();
    }

    /**
     * Returns the SHA-256 of the content covered by the asymmetric signatures.
     *
     * @param id The message identifier.
     * @param timestamp The timestamp, as sent.
     * @param payload The raw body.
     * @return The hash.
     */
    private byte[] asymmetricDigest(String id, String timestamp, byte[] payload) {
        return sha256(content(endpointId + "." + id + "." + timestamp + ".", payload));
    }

    /**
     * Signs a webhook message, such as a delivery request, setting its three headers. Its entity is
     * buffered, so that the bytes sent are the ones signed.
     *
     * @param message The message to sign.
     * @param id The message identifier, the same across the retries of a delivery.
     * @param timestamp The time of the attempt, truncated to seconds.
     * @throws IOException If the entity can't be read.
     * @throws IllegalStateException If no key can sign, as public keys only verify.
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
     * @throws IllegalStateException If no key can sign, as public keys only verify.
     * @see #sign(Message, String, Instant)
     */
    public void sign(Message message, String id) throws IOException {
        sign(message, id, getClock().instant());
    }

    /**
     * Turns a message into an endpoint verification request: signs it with the current time of the
     * clock, as the extension advises, then sets a new {@value #HEADER_CHALLENGE} header, so that
     * it passes the verification the endpoint already has. The request should be a dedicated POST,
     * not a webhook delivery; the extension doesn't define its body, and the endpoint ignores it.
     * Send it without following redirects (see {@link #verifyChallengeResponse(String, Response)}).
     *
     * @param message The request to send.
     * @param id The message identifier, unique to this request.
     * @return The challenge, to give to {@link #verifyChallengeResponse(String, Response)}.
     * @throws IOException If the entity can't be read.
     * @throws IllegalStateException If no key can sign, as public keys only verify.
     */
    public String signChallenge(Message message, String id) throws IOException {
        checkId(id);
        // The signature doesn't cover the challenge: signing first leaves the headers untouched
        // when no key can sign.
        sign(message, id);
        String result = newChallenge();
        message.getHeaders().set(HEADER_CHALLENGE, result, true);
        return result;
    }

    /**
     * Verifies the answer to an endpoint verification challenge: a single signature, equal to the
     * one computed with any of the keys, compared in constant time, identifier included.
     *
     * @param challenge The challenge sent.
     * @param challengeResponse The value of the {@value #HEADER_CHALLENGE_RESPONSE} header
     *     received.
     * @throws WebhookVerificationException If the answer is missing or matches no key.
     */
    public void verifyChallengeResponse(String challenge, String challengeResponse)
            throws WebhookVerificationException {
        Objects.requireNonNull(challenge, "challenge");
        if ((challengeResponse == null) || challengeResponse.isEmpty()) {
            throw new WebhookVerificationException(
                    "Missing " + HEADER_CHALLENGE_RESPONSE + " header");
        }

        boolean matched = false;
        for (Key key : keys) {
            // Every comparison runs, so that the time taken doesn't tell which one matched.
            matched |= DigestUtils.isEqual(challengeResponse(key, challenge), challengeResponse);
        }
        if (!matched) {
            throw new WebhookVerificationException("No matching challenge response found");
        }
    }

    /**
     * Verifies the response of an endpoint to a verification request: a success status and a
     * {@value #HEADER_CHALLENGE_RESPONSE} header matching any of the keys. Redirects must not be
     * followed to get it, as the answer has to come from the registered URL itself: a {@code
     * ClientResource} follows them by default, unless {@code setFollowingRedirects(false)}.
     *
     * @param challenge The challenge sent, returned by {@link #signChallenge(Message, String)}.
     * @param response The response received.
     * @throws WebhookVerificationException If the status isn't a success, the answer is missing,
     *     sent in several headers, or matches no key.
     */
    public void verifyChallengeResponse(String challenge, Response response)
            throws WebhookVerificationException {
        if (!response.getStatus().isSuccess()) {
            throw new WebhookVerificationException(
                    "Endpoint verification answered with status " + response.getStatus().getCode());
        }
        if (response.getHeaders().subList(HEADER_CHALLENGE_RESPONSE, true).size() > 1) {
            // A single signature is expected, never a list.
            throw new WebhookVerificationException(
                    "Several " + HEADER_CHALLENGE_RESPONSE + " headers");
        }
        verifyChallengeResponse(
                challenge, response.getHeaders().getFirstValue(HEADER_CHALLENGE_RESPONSE, true));
    }

    /**
     * Verifies a webhook.
     *
     * @param id The value of the {@value #HEADER_ID} header.
     * @param timestamp The value of the {@value #HEADER_TIMESTAMP} header.
     * @param signatures The value of the {@value #HEADER_SIGNATURE} header.
     * @param payload The raw body.
     * @throws WebhookVerificationException If a header is missing or malformed, the timestamp is
     *     outside the tolerance, or no signature verifies with a key.
     */
    public void verify(String id, String timestamp, String signatures, byte[] payload)
            throws WebhookVerificationException {
        checkHeaders(id, timestamp, signatures);
        Objects.requireNonNull(payload, "payload");
        checkTimestamp(timestamp);

        boolean symmetric = keys.stream().anyMatch(SymmetricKey.class::isInstance);
        boolean asymmetric = keys.stream().anyMatch(AsymmetricKey.class::isInstance);
        List<byte[]> received = new ArrayList<>();
        List<byte[]> receivedAsymmetric = new ArrayList<>();
        for (String signature : signatures.trim().split(" +")) {
            int comma = signature.indexOf(',');
            String version = (comma > 0) ? signature.substring(0, comma) : "";
            boolean isSymmetric = symmetric && SIGNATURE_VERSION.equals(version);
            boolean isAsymmetric =
                    asymmetric
                            && ASYMMETRIC_SIGNATURE_VERSION.equals(version)
                            && (receivedAsymmetric.size() < MAX_ASYMMETRIC_SIGNATURES);
            if (isSymmetric || isAsymmetric) {
                byte[] decoded;
                try {
                    decoded = Base64.getDecoder().decode(signature.substring(comma + 1));
                } catch (IllegalArgumentException _) {
                    // Not a signature of this scheme: ignored like those of other versions.
                    continue;
                }
                if (isSymmetric) {
                    received.add(decoded);
                } else if ((decoded.length == ED25519_SIGNATURE_BYTES)
                        && receivedAsymmetric.stream().noneMatch(r -> Arrays.equals(r, decoded))) {
                    // Only distinct well-formed signatures count towards the limit.
                    receivedAsymmetric.add(decoded);
                }
            }
        }

        if (received.isEmpty() && receivedAsymmetric.isEmpty()) {
            throw new WebhookVerificationException(
                    "No " + versions(symmetric, asymmetric) + " signature found");
        }

        boolean matched = false;
        byte[] digest =
                receivedAsymmetric.isEmpty() ? null : asymmetricDigest(id, timestamp, payload);
        for (Key key : keys) {
            if (key instanceof SymmetricKey symmetricKey) {
                byte[] expected = hmac(symmetricKey.secret(), id, timestamp, payload);
                for (byte[] signature : received) {
                    // Every comparison runs, so that the time taken doesn't tell which one matched.
                    matched |= MessageDigest.isEqual(expected, signature);
                }
            } else if (digest != null) {
                for (byte[] signature : receivedAsymmetric) {
                    matched |= ((AsymmetricKey) key).verify(digest, signature);
                }
            }
        }

        if (!matched) {
            throw new WebhookVerificationException("No matching signature found");
        }
    }

    /**
     * Returns the signature versions verified, for an error message.
     *
     * @param symmetric Whether symmetric keys are held.
     * @param asymmetric Whether asymmetric keys are held.
     * @return The versions.
     */
    private static String versions(boolean symmetric, boolean asymmetric) {
        if (symmetric && asymmetric) {
            return SIGNATURE_VERSION + " or " + ASYMMETRIC_SIGNATURE_VERSION;
        }
        return symmetric ? SIGNATURE_VERSION : ASYMMETRIC_SIGNATURE_VERSION;
    }

    /**
     * Verifies a webhook message, such as a received request. Its entity is buffered, so that it
     * can still be read afterwards.
     *
     * @param message The message to verify.
     * @throws WebhookVerificationException If a header is missing or malformed, the timestamp is
     *     outside the tolerance, or no signature verifies with a key.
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
     *     outside the tolerance, or no signature verifies with a key.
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

    /** A key of either kind. */
    private sealed interface Key permits SymmetricKey, AsymmetricKey {}

    /** A symmetric secret. */
    private static final class SymmetricKey implements Key {

        private final byte[] secret;

        SymmetricKey(byte[] secret) {
            this.secret = secret;
        }

        byte[] secret() {
            return secret;
        }
    }

    /** An ed25519 key pair, whose private key is missing when only the public one is known. */
    private static final class AsymmetricKey implements Key {

        /**
         * Decodes a private key, deriving its public key.
         *
         * @param bytes The 32-byte seed, or the seed followed by the 32-byte public key.
         * @return The key.
         */
        static AsymmetricKey ofPrivate(byte[] bytes) {
            if ((bytes.length != ED25519_KEY_BYTES) && (bytes.length != 2 * ED25519_KEY_BYTES)) {
                throw new IllegalArgumentException(
                        "The webhook private key must have "
                                + ED25519_KEY_BYTES
                                + " or "
                                + (2 * ED25519_KEY_BYTES)
                                + " bytes");
            }
            byte[] seed = Arrays.copyOf(bytes, ED25519_KEY_BYTES);
            try {
                PrivateKey privateKey =
                        KeyFactory.getInstance(ED25519)
                                .generatePrivate(
                                        new PKCS8EncodedKeySpec(concat(PKCS8_PREFIX, seed)));
                // The JCA derives a public key only while generating a pair from random bytes.
                KeyPairGenerator generator = KeyPairGenerator.getInstance(ED25519);
                generator.initialize(NamedParameterSpec.ED25519, new FixedRandom(seed));
                KeyPair pair = generator.generateKeyPair();
                byte[] encoded = pair.getPublic().getEncoded();
                byte[] raw =
                        Arrays.copyOfRange(
                                encoded, encoded.length - ED25519_KEY_BYTES, encoded.length);
                AsymmetricKey result = new AsymmetricKey(privateKey, pair.getPublic(), raw);
                // Only a generator taking the seed from the random source derives the right
                // public key: check it, rather than verify and answer challenges with another.
                byte[] probe = sha256(seed);
                if (!result.verify(probe, result.sign(probe))) {
                    throw new IllegalStateException(
                            "The Ed25519 provider "
                                    + generator.getProvider().getName()
                                    + " can't derive the public key of a webhook private key");
                }
                if ((bytes.length > ED25519_KEY_BYTES)
                        && !Arrays.equals(
                                raw, Arrays.copyOfRange(bytes, ED25519_KEY_BYTES, bytes.length))) {
                    throw new IllegalArgumentException(
                            "The public key of the webhook private key doesn't match its seed");
                }
                return result;
            } catch (GeneralSecurityException e) {
                throw new IllegalArgumentException("The webhook private key is not valid", e);
            }
        }

        /**
         * Decodes a public key.
         *
         * @param raw The 32 bytes of the key.
         * @return The key.
         */
        static AsymmetricKey ofPublic(byte[] raw) {
            if (raw.length != ED25519_KEY_BYTES) {
                throw new IllegalArgumentException(
                        "The webhook public key must have " + ED25519_KEY_BYTES + " bytes");
            }
            try {
                PublicKey publicKey =
                        KeyFactory.getInstance(ED25519)
                                .generatePublic(new X509EncodedKeySpec(concat(X509_PREFIX, raw)));
                return new AsymmetricKey(null, publicKey, raw);
            } catch (GeneralSecurityException e) {
                throw new IllegalArgumentException("The webhook public key is not valid", e);
            }
        }

        private static byte[] concat(byte[] first, byte[] second) {
            byte[] result = Arrays.copyOf(first, first.length + second.length);
            System.arraycopy(second, 0, result, first.length, second.length);
            return result;
        }

        private final PrivateKey privateKey;

        private final PublicKey publicKey;

        private final byte[] rawPublicKey;

        private AsymmetricKey(PrivateKey privateKey, PublicKey publicKey, byte[] rawPublicKey) {
            this.privateKey = privateKey;
            this.publicKey = publicKey;
            this.rawPublicKey = rawPublicKey;
        }

        PrivateKey privateKey() {
            return privateKey;
        }

        byte[] rawPublicKey() {
            return rawPublicKey;
        }

        /** Signs a digest with the private key. */
        byte[] sign(byte[] digest) {
            try {
                Signature signature = Signature.getInstance(ED25519);
                signature.initSign(privateKey);
                signature.update(digest);
                return signature.sign();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Unable to sign the webhook", e);
            }
        }

        /** Verifies a signature of a digest with the public key: false when it doesn't verify. */
        boolean verify(byte[] digest, byte[] received) {
            if (received.length != ED25519_SIGNATURE_BYTES) {
                return false;
            }
            try {
                Signature signature = Signature.getInstance(ED25519);
                signature.initVerify(publicKey);
                signature.update(digest);
                return signature.verify(received);
            } catch (GeneralSecurityException _) {
                return false;
            }
        }
    }

    /** A source of random bytes giving a seed, to derive the public key of a private key. */
    private static final class FixedRandom extends SecureRandom {

        @Serial private static final long serialVersionUID = 1L;

        private final transient byte[] seed;

        FixedRandom(byte[] seed) {
            this.seed = seed.clone();
        }

        @Override
        public void nextBytes(byte[] bytes) {
            if (bytes.length != seed.length) {
                throw new IllegalStateException("Unexpected request of random bytes");
            }
            System.arraycopy(seed, 0, bytes, 0, seed.length);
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
