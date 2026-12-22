/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.representation;

import java.io.ByteArrayInputStream;
import org.restlet.data.MediaType;

/**
 * Representation wrapping a byte array. Its size is the number of wrapped bytes, unless an expected
 * size is given, so that a connector can announce it, with a Content-Length header for example.
 *
 * @author Jerome Louvel
 */
public class ByteArrayRepresentation extends InputRepresentation {

    /**
     * Constructor.
     *
     * @param byteArray The byte array to wrap.
     */
    public ByteArrayRepresentation(byte[] byteArray) {
        super(new ByteArrayInputStream(byteArray), null, byteArray.length);
    }

    /**
     * @param byteArray The byte array to wrap.
     * @param offSet The offset inside the byte array.
     * @param length The length to expose inside the byte array.
     */
    public ByteArrayRepresentation(byte[] byteArray, int offSet, int length) {
        super(new ByteArrayInputStream(byteArray, offSet, length), null, length);
    }

    /**
     * @param byteArray The byte array to wrap.
     * @param offSet The offset inside the byte array.
     * @param length The length to expose inside the byte array.
     * @param mediaType
     */
    public ByteArrayRepresentation(byte[] byteArray, int offSet, int length, MediaType mediaType) {
        super(new ByteArrayInputStream(byteArray, offSet, length), mediaType, length);
    }

    /**
     * @param byteArray The byte array to wrap.
     * @param offSet The offset inside the byte array.
     * @param length The length to expose inside the byte array.
     * @param mediaType The media type.
     * @param expectedSize
     */
    public ByteArrayRepresentation(
            byte[] byteArray, int offSet, int length, MediaType mediaType, long expectedSize) {
        super(new ByteArrayInputStream(byteArray, offSet, length), mediaType, expectedSize);
    }

    /**
     * Constructor.
     *
     * @param byteArray The byte array to wrap.
     * @param mediaType The media type.
     */
    public ByteArrayRepresentation(byte[] byteArray, MediaType mediaType) {
        super(new ByteArrayInputStream(byteArray), mediaType, byteArray.length);
    }

    /**
     * @param byteArray The byte array to wrap.
     * @param mediaType The media type.
     * @param expectedSize
     */
    public ByteArrayRepresentation(byte[] byteArray, MediaType mediaType, long expectedSize) {
        super(new ByteArrayInputStream(byteArray), mediaType, expectedSize);
    }
}
