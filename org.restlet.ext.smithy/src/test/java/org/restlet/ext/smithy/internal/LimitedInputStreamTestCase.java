/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.smithy.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import org.restlet.ext.smithy.internal.SmithyServerHost.LimitedInputStream;

/** The request body limit, applied to the whole body or to each event message of a stream. */
class LimitedInputStreamTestCase {
    /** An event message of the given total length: its length prelude, then filler bytes. */
    private static byte[] event(int total) {
        return ByteBuffer.allocate(total).putInt(total).array();
    }

    private static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    /** A stream returning one byte per read, which splits every prelude across reads. */
    private static InputStream trickle(byte[] bytes) {
        return new FilterInputStream(new ByteArrayInputStream(bytes)) {
            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                return super.read(buffer, offset, Math.min(length, 1));
            }
        };
    }

    @Test
    void eventsWithinTheLimitAreRead() throws IOException {
        byte[] body = concat(event(16), event(32), event(16));
        var in = new LimitedInputStream(trickle(body), 32, true);
        assertEquals(body.length, in.readAllBytes().length);
        assertFalse(in.isExceeded());
    }

    @Test
    void largeEventReadByteByByteIsRejected() {
        var in =
                new LimitedInputStream(
                        new ByteArrayInputStream(concat(event(16), event(33))), 32, true);
        assertThrows(
                IOException.class,
                () -> {
                    while (in.read() >= 0) {
                        // Reads byte by byte.
                    }
                });
        assertTrue(in.isExceeded());
    }

    @Test
    void largeEventInASplitPreludeIsRejected() {
        var in = new LimitedInputStream(trickle(concat(event(16), event(64))), 32, true);
        assertThrows(IOException.class, in::readAllBytes);
        assertTrue(in.isExceeded());
    }

    @Test
    void skippedEventsAreCounted() throws IOException {
        var in =
                new LimitedInputStream(
                        new ByteArrayInputStream(concat(event(16), event(64))), 32, true);
        assertEquals(0, in.skip(-1));
        assertEquals(0, in.skip(0));
        assertEquals(16, in.skip(16));
        assertThrows(IOException.class, () -> in.skip(16));
        assertTrue(in.isExceeded());
    }

    @Test
    void lengthBelowThePreludeIsNotCountedAsAnEvent() throws IOException {
        // The decoder rejects such a length; the limit only reads the next prelude.
        byte[] body = concat(ByteBuffer.allocate(4).putInt(2).array(), event(8));
        var in = new LimitedInputStream(trickle(body), 32, true);
        assertEquals(body.length, in.readAllBytes().length);
        assertFalse(in.isExceeded());
    }

    @Test
    void wholeBodyIsLimited() throws IOException {
        var within = new LimitedInputStream(new ByteArrayInputStream(new byte[32]), 32, false);
        assertEquals(32, within.readAllBytes().length);
        var beyond = new LimitedInputStream(new ByteArrayInputStream(new byte[33]), 32, false);
        assertThrows(IOException.class, () -> beyond.skip(64));
        assertTrue(beyond.isExceeded());
    }

    @Test
    void markIsNotSupported() {
        var in = new LimitedInputStream(new ByteArrayInputStream(event(8)), 32, true);
        in.mark(8);
        assertFalse(in.markSupported());
        assertThrows(IOException.class, in::reset);
    }
}
