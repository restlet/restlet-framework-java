/**
 * Copyright 2005-2026 Qlik
 * 
 * The contents of this file is subject to the terms of the Apache 2.0 open
 * source license available at http://www.opensource.org/licenses/apache-2.0
 * 
 * Restlet is a registered trademark of QlikTech International AB.
 */

package org.restlet.engine.header;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.restlet.data.Header;
import org.restlet.data.Warning;

/** Unit tests for {@link WarningReader}. */
@SuppressWarnings("deprecation")
class WarningReaderTestCase {

    @Test
    void readValue_withoutDate_parsesCodeAgentAndText() throws IOException {
        WarningReader reader = new WarningReader("110 agent \"text\"");
        Warning warning = reader.readValue();

        assertEquals(110, warning.getStatus().getCode());
        assertEquals("agent", warning.getAgent());
        assertEquals("text", warning.getText());
        assertNull(warning.getDate());
    }

    @Test
    void readValue_withDate_parsesAllFields() throws IOException {
        WarningReader reader =
                new WarningReader("110 agent \"text\" \"Thu, 01 Jan 1970 00:00:00 GMT\"");
        Warning warning = reader.readValue();

        assertEquals(110, warning.getStatus().getCode());
        assertEquals("agent", warning.getAgent());
        assertEquals("text", warning.getText());
        assertNotNull(warning.getDate());
    }

    @Test
    void readValue_malformedHeader_throwsIOException() {
        WarningReader reader = new WarningReader("110 agent");
        assertThrows(IOException.class, reader::readValue);
    }

    @Test
    void addValues_appendsParsedWarningToCollection() {
        Header header = new Header("Warning", "110 agent \"text\"");
        List<Warning> collection = new ArrayList<>();

        WarningReader.addValues(header, collection);

        assertEquals(1, collection.size());
        assertEquals("agent", collection.get(0).getAgent());
    }

    @Test
    void readValue_withoutAgent_usesThePseudonymForUnknown() throws IOException {
        // Sent by real servers, although the RFC requires a warn-agent (issue #1184)
        WarningReader reader = new WarningReader("400 \"Key not found in request!\"");
        Warning warning = reader.readValue();

        assertEquals(400, warning.getStatus().getCode());
        assertEquals("-", warning.getAgent());
        assertEquals("Key not found in request!", warning.getText());
        assertNull(warning.getDate());
    }

    @Test
    void addValues_withoutAgent_isRelayedByTheWriter() {
        List<Warning> collection = new ArrayList<>();

        WarningReader.addValues(
                new Header("Warning", "400 \"Key not found in request!\""), collection);

        assertEquals("400 - \"Key not found in request!\"", WarningWriter.write(collection));
    }

    @Test
    void addValues_list_readsAllTheWarnings() {
        List<Warning> collection = new ArrayList<>();

        WarningReader.addValues(
                new Header(
                        "Warning", "110 cache.example.com:8080 \"Stale\", 112 - \"Disconnected\""),
                collection);

        assertEquals(2, collection.size());
        assertEquals("cache.example.com:8080", collection.get(0).getAgent());
        assertEquals("Stale", collection.get(0).getText());
        assertEquals(112, collection.get(1).getStatus().getCode());
        assertEquals("Disconnected", collection.get(1).getText());
    }

    @Test
    void addValues_listWithDates_readsAllTheWarnings() {
        List<Warning> collection = new ArrayList<>();

        WarningReader.addValues(
                new Header(
                        "Warning",
                        "110 a \"t1\" \"Thu, 01 Jan 1970 00:00:00 GMT\", 299 b \"t2\""),
                collection);

        assertEquals(2, collection.size());
        assertNotNull(collection.get(0).getDate());
        assertNull(collection.get(1).getDate());
        assertEquals("t2", collection.get(1).getText());
    }

    @Test
    void readValue_nonNumericCode_throwsIOException() {
        WarningReader reader = new WarningReader("abc - \"text\"");
        assertThrows(IOException.class, reader::readValue);
    }

    @Test
    void addValues_nonNumericCode_isIgnoredWithoutException() {
        List<Warning> collection = new ArrayList<>();

        assertDoesNotThrow(
                () -> WarningReader.addValues(new Header("Warning", "abc - \"text\""), collection));

        assertEquals(0, collection.size());
    }
}
