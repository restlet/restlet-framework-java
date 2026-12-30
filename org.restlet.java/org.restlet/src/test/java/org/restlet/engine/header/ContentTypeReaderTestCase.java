/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.header;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.restlet.data.CharacterSet;
import org.restlet.data.MediaType;

class ContentTypeReaderTestCase {

    @Test
    void readValue_knownMediaTypeInAnotherCase_isRecognized() throws IOException {
        ContentType result = new ContentTypeReader("Application/JSON").readValue();
        assertEquals(MediaType.APPLICATION_JSON, result.getMediaType());

        result = new ContentTypeReader("Text/HTML; Charset=Utf-8").readValue();
        assertEquals(MediaType.TEXT_HTML, result.getMediaType());
        assertEquals(CharacterSet.UTF_8, result.getCharacterSet());
    }

    @Test
    void readValue_unknownMediaType_keepsItsCase() throws IOException {
        ContentType result = new ContentTypeReader("application/vnd.Test+json").readValue();
        assertEquals("application/vnd.Test+json", result.getMediaType().getName());
    }
}
