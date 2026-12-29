/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.engine.connector.AddressRefusedException;

class ReconnectPolicyTestCase {

    @Test
    void growsTheDelayUpToItsMaximum() {
        ReconnectPolicy policy =
                ReconnectPolicy.DEFAULT
                        .withInitialDelay(Duration.ofMillis(100))
                        .withMultiplier(3)
                        .withMaxDelay(Duration.ofSeconds(1))
                        .withJitter(0);
        assertEquals(Duration.ofMillis(100), policy.delay(1));
        assertEquals(Duration.ofMillis(300), policy.delay(2));
        assertEquals(Duration.ofMillis(900), policy.delay(3));
        assertEquals(Duration.ofSeconds(1), policy.delay(4));
        assertEquals(Duration.ofSeconds(1), policy.delay(1_000));
        assertThrows(IllegalArgumentException.class, () -> policy.delay(0));
    }

    @Test
    void variesTheDelayWithinTheJitter() {
        ReconnectPolicy policy =
                ReconnectPolicy.DEFAULT
                        .withInitialDelay(Duration.ofMillis(1_000))
                        .withMaxDelay(Duration.ofSeconds(10))
                        .withJitter(0.5);
        for (int i = 0; i < 100; i++) {
            long delay = policy.delay(1).toMillis();
            assertTrue(delay >= 500 && delay <= 1_500, Long.toString(delay));
        }
    }

    @Test
    void stopsAfterTheMaximumAttempts() {
        ReconnectPolicy policy = ReconnectPolicy.DEFAULT.withMaxAttempts(2);
        assertTrue(policy.shouldRetry(1, null));
        assertTrue(policy.shouldRetry(2, new IOException("drop")));
        assertFalse(policy.shouldRetry(3, null));
        assertFalse(ReconnectPolicy.NEVER.shouldRetry(1, null));
        assertTrue(ReconnectPolicy.DEFAULT.shouldRetry(Integer.MAX_VALUE, null));
    }

    @Test
    void doesNotRetryClientErrorsByDefault() {
        assertFalse(ReconnectPolicy.isRetryable(refused(Status.CLIENT_ERROR_UNAUTHORIZED)));
        assertFalse(ReconnectPolicy.isRetryable(refused(Status.CLIENT_ERROR_FORBIDDEN)));
        assertFalse(
                ReconnectPolicy.isRetryable(
                        new IOException("wrapped", refused(Status.CLIENT_ERROR_NOT_FOUND))));
        assertFalse(ReconnectPolicy.isRetryable(refused(Status.SUCCESS_OK)));
        assertTrue(ReconnectPolicy.isRetryable(refused(Status.CLIENT_ERROR_REQUEST_TIMEOUT)));
        assertTrue(ReconnectPolicy.isRetryable(refused(Status.CLIENT_ERROR_TOO_MANY_REQUESTS)));
        assertTrue(ReconnectPolicy.isRetryable(refused(Status.SERVER_ERROR_SERVICE_UNAVAILABLE)));
        assertTrue(ReconnectPolicy.isRetryable(new IOException("reset")));
        assertTrue(ReconnectPolicy.isRetryable(null));
        assertTrue(ReconnectPolicy.isRetryable(new SocketTimeoutException("Read timed out")));
        assertTrue(ReconnectPolicy.isRetryable(new InterruptedIOException("Read timed out")));
        assertFalse(
                ReconnectPolicy.isRetryable(new IOException("stop", new InterruptedException())));
    }

    @Test
    void doesNotRetryRefusedAddressesByDefault() {
        AddressRefusedException refused =
                new AddressRefusedException(
                        "internal.example", new InetSocketAddress("127.0.0.1", 80));
        assertFalse(ReconnectPolicy.isRetryable(refused));
        assertFalse(ReconnectPolicy.isRetryable(new IOException("wrapped", refused)));
    }

    @Test
    void doesNotRetryOnceTheThreadIsInterrupted() {
        Thread.currentThread().interrupt();
        try {
            assertFalse(ReconnectPolicy.isRetryable(new IOException("reset")));
        } finally {
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    void usesTheGivenPredicate() {
        ReconnectPolicy policy = ReconnectPolicy.DEFAULT.withRetryable(failure -> failure == null);
        assertTrue(policy.shouldRetry(1, null));
        assertFalse(policy.shouldRetry(1, new IOException("drop")));
    }

    @Test
    void validatesItsSettings() {
        ReconnectPolicy policy = ReconnectPolicy.DEFAULT;
        assertThrows(
                IllegalArgumentException.class,
                () -> policy.withInitialDelay(Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class, () -> policy.withMultiplier(0.5));
        assertThrows(IllegalArgumentException.class, () -> policy.withJitter(1.5));
        assertThrows(IllegalArgumentException.class, () -> policy.withMaxAttempts(-2));
        assertThrows(NullPointerException.class, () -> policy.withRetryable(null));
        assertEquals(Duration.ofSeconds(1), policy.getInitialDelay());
        assertEquals(2.0, policy.getMultiplier());
        assertEquals(Duration.ofSeconds(30), policy.getMaxDelay());
        assertEquals(0.2, policy.getJitter());
        assertEquals(-1, policy.getMaxAttempts());
    }

    private static UnexpectedResponseException refused(Status status) {
        UnexpectedResponseException e =
                new UnexpectedResponseException("refused", status, MediaType.TEXT_HTML);
        assertEquals(status, e.getStatus());
        assertEquals(MediaType.TEXT_HTML, e.getMediaType());
        return e;
    }
}
