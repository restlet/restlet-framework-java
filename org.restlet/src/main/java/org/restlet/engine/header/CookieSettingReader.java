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
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Locale;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.restlet.Context;
import org.restlet.data.CookieSetting;
import org.restlet.data.Parameter;
import org.restlet.engine.util.DateUtils;
import org.restlet.engine.util.StringUtils;

/**
 * Cookie setting header reader.
 *
 * <p>The commentURL and port attributes are not supported yet.
 *
 * @author Jerome Louvel
 */
public class CookieSettingReader extends HeaderReader<CookieSetting> {

    private static final String NAME_SET_ACCESS_RESTRICTED = "httpOnly";

    private static final String NAME_SET_COMMENT = "comment";

    private static final String NAME_SET_DISCARD = "discard";

    private static final String NAME_SET_DOMAIN = "domain";

    private static final String NAME_SET_EXPIRES = "expires";

    private static final String NAME_SET_MAX_AGE = "max-age";

    private static final String NAME_SET_PATH = "path";

    private static final String NAME_SET_SECURE = "secure";

    private static final String NAME_SET_VERSION = "version";

    /**
     * Parses the given String to a CookieSetting
     *
     * @param cookieSetting The cookie setting as String to parse.
     * @return the CookieSetting parsed from the String
     * @throws IllegalArgumentException Thrown if the String cannot be parsed as CookieSetting.
     */
    public static CookieSetting read(String cookieSetting) throws IllegalArgumentException {
        CookieSettingReader cr = new CookieSettingReader(cookieSetting);

        try {
            return cr.readValue();
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not read the cookie setting", e);
        }
    }

    /** The cached pair. Used by the readPair() method. */
    private volatile Parameter cachedPair;

    /** The global cookie specification version. */
    private final int globalVersion;

    /**
     * Constructor.
     *
     * @param header The header to read.
     */
    public CookieSettingReader(String header) {
        super(header);
        this.cachedPair = null;
        this.globalVersion = -1;
    }

    /**
     * Reads the next pair as a parameter.
     *
     * @return The next pair as a parameter.
     * @throws IOException
     */
    private Parameter readPair() throws IOException {
        if (this.cachedPair != null) {
            Parameter pair = this.cachedPair;
            this.cachedPair = null;
            return pair;
        }

        Parameter result = null;

        boolean readingName = true;
        StringBuilder nameBuffer = new StringBuilder();
        StringBuilder valueBuffer = new StringBuilder();
        int nextChar = 0;

        while ((result == null) && (nextChar != -1)) {
            nextChar = read();

            if (readingName) {
                if (nameBuffer.isEmpty() && HeaderUtils.isSpace(nextChar)) {
                    // Skip spaces
                } else if ((nextChar == -1) || (nextChar == ';') || (nextChar == ',')) {
                    if (!nameBuffer.isEmpty()) {
                        // End of a pair with no value
                        result = Parameter.create(nameBuffer, null);
                    } else if (nextChar == -1) {
                        // Do nothing and return a null preference
                    } else {
                        throw new IOException(
                                "Empty cookie name detected. Please check your cookies");
                    }
                } else if (nextChar == '=') {
                    readingName = false;
                } else if (HeaderUtils.isTokenChar(nextChar) || (this.globalVersion < 1)) {
                    nameBuffer.append((char) nextChar);
                } else {
                    throw new IOException(
                            "Separator and control characters are not allowed within a token. Please check your cookie header");
                }
            } else {
                // reading value
                if (valueBuffer.isEmpty() && HeaderUtils.isSpace(nextChar)) {
                    // Skip spaces
                } else if ((nextChar == -1) || (nextChar == ';')) {
                    // End of pair
                    result = Parameter.create(nameBuffer, valueBuffer);
                } else if ((nextChar == '"') && (valueBuffer.isEmpty())) {
                    // Step back
                    unread();
                    valueBuffer.append(readQuotedString());
                } else if (HeaderUtils.isTokenChar(nextChar) || (this.globalVersion < 1)) {
                    valueBuffer.append((char) nextChar);
                } else {
                    throw new IOException(
                            "Separator and control characters are not allowed within a token. Please check your cookie header");
                }
            }
        }

        return result;
    }

    @Override
    public CookieSetting readValue() throws IOException {
        Parameter pair;

        // Unexpected special attributes
        // Silently ignore it as it may have been introduced by new specifications
        do {
            if ((pair = readPair()) == null) {
                return null;
            }
        } while (pair.getName().charAt(0) == '$');

        // Set the cookie name and value
        CookieSetting result = new CookieSetting(pair.getName(), pair.getValue());

        // Max-Age takes precedence over Expires, whatever their order (RFC 6265 section 5.3)
        boolean maxAgeRead = false;

        while ((pair = readPair()) != null) {
            if (NAME_SET_PATH.equalsIgnoreCase(pair.getName())) {
                result.setPath(pair.getValue());
            } else if (NAME_SET_DOMAIN.equalsIgnoreCase(pair.getName())) {
                result.setDomain(pair.getValue());
            } else if (NAME_SET_COMMENT.equalsIgnoreCase(pair.getName())) {
                result.setComment(pair.getValue());
            } else if (NAME_SET_DISCARD.equalsIgnoreCase(pair.getName())) {
                result.setMaxAge(-1);
            } else if (NAME_SET_EXPIRES.equalsIgnoreCase(pair.getName())) {
                Date expires = CookieDate.parse(pair.getValue());
                if (expires == null) {
                    // Ignore the "expires" header
                    Context.getCurrentLogger()
                            .warning(
                                    "Ignoring cookie setting expiration date. Unable to parse the date: "
                                            + pair.getValue());
                } else if (!maxAgeRead) {
                    result.setMaxAge(fromExpirationDateToMaxAge(expires));
                }
            } else if (NAME_SET_MAX_AGE.equalsIgnoreCase(pair.getName())) {
                maxAgeRead = true;
                try {
                    result.setMaxAge(Integer.parseInt(pair.getValue()));
                } catch (NumberFormatException numberFormatException) {
                    result.setMaxAge(Integer.MAX_VALUE);
                    Context.getCurrentLogger()
                            .warning(
                                    "Unable to parse the cookie setting max-age value \""
                                            + pair.getValue()
                                            + "\", used Integer.MAX_VALUE instead: "
                                            + Integer.MAX_VALUE);
                }
            } else if (NAME_SET_SECURE.equalsIgnoreCase(pair.getName())) {
                if (StringUtils.isNullOrEmpty(pair.getValue())) {
                    result.setSecure(true);
                }
            } else if (NAME_SET_ACCESS_RESTRICTED.equalsIgnoreCase(pair.getName())) {
                if (StringUtils.isNullOrEmpty(pair.getValue())) {
                    result.setAccessRestricted(true);
                }
            } else if (NAME_SET_VERSION.equalsIgnoreCase(pair.getName())) {
                result.setVersion(Integer.parseInt(pair.getValue()));
            } else {
                // Silently ignore the parameter as it may have been introduced by new
                // specifications
                Context.getCurrentLogger()
                        .log(
                                Level.FINE,
                                "The \"{0}\" attribute is not supported yet for cookie settings. Ignoring it.",
                                pair.getName());
            }
        }

        return result;
    }

    private static int fromExpirationDateToMaxAge(final Date expires) {
        final Date current = new Date(System.currentTimeMillis());

        // A date too far away for an int number of seconds is capped (#1789)
        return DateUtils.after(current, expires)
                ? (int) Math.min((expires.getTime() - current.getTime()) / 1000, Integer.MAX_VALUE)
                : 0;
    }

    /**
     * Reads an "Expires" date with the algorithm of RFC 6265 section 5.1.1: the time, the day, the
     * month and the year are searched among the tokens of the value, the other tokens (such as the
     * day of the week or the time zone) are not read, and the date is a GMT one.
     */
    private static final class CookieDate {

        private static final Pattern DELIMITERS =
                Pattern.compile("[\\t\\x20-\\x2F\\x3B-\\x40\\x5B-\\x60\\x7B-\\x7E]+");

        private static final Pattern TIME_TOKEN =
                Pattern.compile("(\\d{1,2}):(\\d{1,2}):(\\d{1,2})(?:\\D.*)?");

        private static final Pattern DAY_TOKEN = Pattern.compile("(\\d{1,2})(?:\\D.*)?");

        private static final Pattern YEAR_TOKEN = Pattern.compile("(\\d{2,4})(?:\\D.*)?");

        private static final String MONTHS = "janfebmaraprmayjunjulaugsepoctnovdec";

        /** The hour, minute and second, or null if not found yet. */
        private int[] time;

        private Integer day;

        private Integer month;

        private Integer year;

        /**
         * Parses an "Expires" value.
         *
         * @param value The value, possibly null.
         * @return The date, or null if the value does not contain a valid date.
         */
        static Date parse(String value) {
            CookieDate result = new CookieDate();

            if (value != null) {
                for (String token : DELIMITERS.split(value)) {
                    result.accept(token);
                }
            }

            return result.toDate();
        }

        /** A token fills at most one of the missing parts, tried in the order of the RFC. */
        private void accept(String token) {
            if (!readTime(token) && !readDay(token) && !readMonth(token)) {
                readYear(token);
            }
        }

        private boolean readTime(String token) {
            Matcher matcher = TIME_TOKEN.matcher(token);
            boolean found = (time == null) && matcher.matches();

            if (found) {
                time =
                        new int[] {
                            Integer.parseInt(matcher.group(1)),
                            Integer.parseInt(matcher.group(2)),
                            Integer.parseInt(matcher.group(3))
                        };
            }

            return found;
        }

        private boolean readDay(String token) {
            Matcher matcher = DAY_TOKEN.matcher(token);
            boolean found = (day == null) && matcher.matches();

            if (found) {
                day = Integer.valueOf(matcher.group(1));
            }

            return found;
        }

        private boolean readMonth(String token) {
            if ((month != null) || (token.length() < 3)) {
                return false;
            }

            int index = MONTHS.indexOf(token.substring(0, 3).toLowerCase(Locale.ROOT));
            boolean found = (index >= 0) && (index % 3 == 0);

            if (found) {
                month = index / 3 + 1;
            }

            return found;
        }

        private void readYear(String token) {
            Matcher matcher = YEAR_TOKEN.matcher(token);

            if ((year == null) && matcher.matches()) {
                int value = Integer.parseInt(matcher.group(1));

                if (value <= 69) {
                    year = value + 2000;
                } else if (value <= 99) {
                    year = value + 1900;
                } else {
                    year = value;
                }
            }
        }

        private Date toDate() {
            if ((time == null)
                    || (day == null)
                    || (month == null)
                    || (year == null)
                    || (year < 1601)) {
                return null;
            }

            try {
                return Date.from(
                        LocalDateTime.of(year, month, day, time[0], time[1], time[2])
                                .toInstant(ZoneOffset.UTC));
            } catch (DateTimeException e) {
                // Impossible date or time, such as the 31st of February
                return null;
            }
        }
    }
}
