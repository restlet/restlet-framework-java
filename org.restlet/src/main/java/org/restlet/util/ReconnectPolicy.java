/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.util;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import org.restlet.data.Status;
import org.restlet.engine.connector.AddressRefusedException;

/**
 * When and how often a long-lived connection, such as an event stream or a WebSocket session, is
 * opened again after it dropped or failed to open: an exponential backoff with jitter, a maximum
 * number of attempts in a row, and a predicate deciding which failures are worth another attempt.
 * Immutable; each {@code with} method returns a copy.
 *
 * <p>Attempts are counted from the last time the connection delivered something: the first attempt
 * after a drop waits {@link #getInitialDelay()}, each next one {@link #getMultiplier()} times
 * longer, up to {@link #getMaxDelay()}, each delay varied by up to {@link #getJitter()} of itself
 * so that clients dropped together don't come back together.
 *
 * <p>By default, failures are retried except an {@link UnexpectedResponseException} for a client
 * error other than 408 (Request Timeout) and 429 (Too Many Requests), such as 401, 403 or 404, or
 * for a successful response that isn't what was asked for, except an address refused by the address
 * filter of the client, and except an interruption.
 */
public final class ReconnectPolicy {

    /**
     * The default policy: 1 second, doubling up to 30 seconds, 20% of jitter, unlimited attempts,
     * failures retried as {@link #isRetryable(Throwable)} says.
     */
    public static final ReconnectPolicy DEFAULT =
            new ReconnectPolicy(
                    Duration.ofSeconds(1),
                    2.0,
                    Duration.ofSeconds(30),
                    0.2,
                    -1,
                    ReconnectPolicy::isRetryable);

    /** A policy that never opens a connection again. */
    public static final ReconnectPolicy NEVER = DEFAULT.withMaxAttempts(0);

    private final Duration initialDelay;

    private final double multiplier;

    private final Duration maxDelay;

    private final double jitter;

    private final int maxAttempts;

    private final Predicate<Throwable> retryable;

    private ReconnectPolicy(
            Duration initialDelay,
            double multiplier,
            Duration maxDelay,
            double jitter,
            int maxAttempts,
            Predicate<Throwable> retryable) {
        this.initialDelay = initialDelay;
        this.multiplier = multiplier;
        this.maxDelay = maxDelay;
        this.jitter = jitter;
        this.maxAttempts = maxAttempts;
        this.retryable = retryable;
    }

    /**
     * Whether a failure is worth another attempt by default: not once the current thread is
     * interrupted, nor for an {@link InterruptedException} or an {@link
     * UnexpectedResponseException}, found among its causes, with a client error status other than
     * 408 and 429, or with a successful status (the response isn't what was asked for), nor for an
     * {@link AddressRefusedException}, as the address filter of the client would most likely refuse
     * the address again. A read timeout, such as a {@link java.net.SocketTimeoutException} or
     * another {@link java.io.InterruptedIOException}, is retried.
     *
     * @param failure The failure, or null for a connection that ended normally.
     * @return True to try again.
     */
    public static boolean isRetryable(Throwable failure) {
        if (Thread.currentThread().isInterrupted()) {
            return false;
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if ((cause instanceof InterruptedException)
                    || (cause instanceof AddressRefusedException)) {
                return false;
            }
            if (cause instanceof UnexpectedResponseException unexpected) {
                Status status = unexpected.getStatus();
                if (status.isSuccess()) {
                    return false;
                }
                if (status.isClientError()) {
                    return status.getCode() == 408 || status.getCode() == 429;
                }
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return true;
    }

    /**
     * Returns the delay before the first attempt after a drop.
     *
     * @return The initial delay.
     */
    public Duration getInitialDelay() {
        return initialDelay;
    }

    /**
     * Returns this policy with another initial delay.
     *
     * @param value The delay before the first attempt after a drop, zero or more.
     * @return A copy of this policy.
     */
    public ReconnectPolicy withInitialDelay(Duration value) {
        return new ReconnectPolicy(
                nonNegative(value, "initialDelay"),
                multiplier,
                maxDelay,
                jitter,
                maxAttempts,
                retryable);
    }

    /**
     * Returns the factor between two delays in a row.
     *
     * @return The multiplier, 1 or more.
     */
    public double getMultiplier() {
        return multiplier;
    }

    /**
     * Returns this policy with another multiplier.
     *
     * @param value The factor between two delays in a row, 1 for a fixed delay.
     * @return A copy of this policy.
     */
    public ReconnectPolicy withMultiplier(double value) {
        if (!(value >= 1.0) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("The multiplier must be 1 or more");
        }
        return new ReconnectPolicy(initialDelay, value, maxDelay, jitter, maxAttempts, retryable);
    }

    /**
     * Returns the longest delay.
     *
     * @return The maximum delay.
     */
    public Duration getMaxDelay() {
        return maxDelay;
    }

    /**
     * Returns this policy with another maximum delay.
     *
     * @param value The longest delay, zero or more.
     * @return A copy of this policy.
     */
    public ReconnectPolicy withMaxDelay(Duration value) {
        return new ReconnectPolicy(
                initialDelay,
                multiplier,
                nonNegative(value, "maxDelay"),
                jitter,
                maxAttempts,
                retryable);
    }

    /**
     * Returns the fraction by which a delay varies at random, up or down.
     *
     * @return The jitter, from 0 to 1.
     */
    public double getJitter() {
        return jitter;
    }

    /**
     * Returns this policy with another jitter.
     *
     * @param value The fraction by which a delay varies at random, from 0 (none) to 1.
     * @return A copy of this policy.
     */
    public ReconnectPolicy withJitter(double value) {
        if (!(value >= 0.0 && value <= 1.0)) {
            throw new IllegalArgumentException("The jitter must be between 0 and 1");
        }
        return new ReconnectPolicy(
                initialDelay, multiplier, maxDelay, value, maxAttempts, retryable);
    }

    /**
     * Returns the most attempts in a row, without anything delivered in between.
     *
     * @return The maximum attempts, or -1 for no limit.
     */
    public int getMaxAttempts() {
        return maxAttempts;
    }

    /**
     * Returns this policy with another maximum number of attempts.
     *
     * @param value The most attempts in a row, 0 to never try again, or -1 for no limit.
     * @return A copy of this policy.
     */
    public ReconnectPolicy withMaxAttempts(int value) {
        if (value < -1) {
            throw new IllegalArgumentException("The maximum attempts must be -1 or more");
        }
        return new ReconnectPolicy(initialDelay, multiplier, maxDelay, jitter, value, retryable);
    }

    /**
     * Returns this policy deciding which failures are retried with a predicate, such as one
     * extending {@link #isRetryable(Throwable)}.
     *
     * @param value Given a failure, or null for a connection that ended normally, true to try
     *     again.
     * @return A copy of this policy.
     */
    public ReconnectPolicy withRetryable(Predicate<Throwable> value) {
        return new ReconnectPolicy(
                initialDelay,
                multiplier,
                maxDelay,
                jitter,
                maxAttempts,
                Objects.requireNonNull(value, "retryable"));
    }

    /**
     * Whether to make an attempt after a drop or a failed attempt.
     *
     * @param attempt The attempt about to be made, from 1 after the last delivery.
     * @param failure Why the last connection ended or failed, or null if it ended normally.
     * @return True to make the attempt, after {@link #delay(int)}.
     */
    public boolean shouldRetry(int attempt, Throwable failure) {
        return (maxAttempts < 0 || attempt <= maxAttempts) && retryable.test(failure);
    }

    /**
     * The delay before an attempt, jitter included.
     *
     * @param attempt The attempt, from 1 after the last delivery.
     * @return The delay.
     */
    public Duration delay(int attempt) {
        if (attempt < 1) {
            throw new IllegalArgumentException("Attempts are counted from 1");
        }
        double base =
                Math.min(
                        maxDelay.toMillis(),
                        initialDelay.toMillis() * Math.pow(multiplier, Math.min(attempt - 1, 64)));
        double varied =
                jitter == 0.0
                        ? base
                        : base * (1 + jitter * (2 * ThreadLocalRandom.current().nextDouble() - 1));
        return Duration.ofMillis(Math.round(Math.clamp(varied, 0, maxDelay.toMillis())));
    }

    private static Duration nonNegative(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isNegative()) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }
}
