/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.header;

import java.io.IOException;
import java.util.Collection;
import org.restlet.data.Header;
import org.restlet.data.Status;
import org.restlet.data.Warning;
import org.restlet.engine.util.DateUtils;

/**
 * Warning header reader.
 *
 * @author Thierry Boileau
 * @deprecated The "Warning" header is obsoleted by RFC 9111 (section 5.5). It is still read and
 *     written for compatibility, but it is not supposed to be generated any more: use "Age" and
 *     "Cache-Control" instead.
 */
@Deprecated(since = "2.7.1")
public class WarningReader extends HeaderReader<Warning> {

    /**
     * Adds values to the given collection.
     *
     * @param header The header to read.
     * @param collection The collection to update.
     */
    public static void addValues(Header header, Collection<Warning> collection) {
        new WarningReader(header.getValue()).addValues(collection);
    }

    /**
     * Constructor.
     *
     * @param header The header to read.
     */
    public WarningReader(String header) {
        super(header);
    }

    @Override
    public Warning readValue() throws IOException {
        Warning result = new Warning();

        String code = readToken();
        skipSpaces();
        // Some servers omit the mandatory warn-agent: "-" is the pseudonym for "unknown"
        String agent = (peek() == '"') ? "-" : readRawText();
        skipSpaces();
        String text = readQuotedString();
        // The date is not mandatory, and what follows may be the next warning
        skipSpaces();
        String date = null;
        if (peek() == '"') {
            date = readQuotedString();
        }

        if ((code == null) || (agent == null) || (text == null)) {
            throw new IOException("Warning header malformed.");
        }

        try {
            result.setStatus(Status.valueOf(Integer.parseInt(code)));
        } catch (NumberFormatException nfe) {
            throw new IOException(
                    "Warning header malformed: invalid warn-code \"" + code + "\".", nfe);
        }

        result.setAgent(agent);
        result.setText(text);
        if (date != null) {
            result.setDate(DateUtils.parse(date));
        }

        return result;
    }
}
