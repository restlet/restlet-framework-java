/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.header;

import static java.lang.Boolean.parseBoolean;
import static java.util.logging.Level.FINE;
import static java.util.logging.Level.WARNING;
import static org.restlet.data.Digest.ALGORITHM_MD5;
import static org.restlet.data.Disposition.TYPE_NONE;
import static org.restlet.data.Method.OPTIONS;
import static org.restlet.data.Range.RANGE_BYTES_UNIT;
import static org.restlet.data.Range.isBytesRange;
import static org.restlet.data.Status.CLIENT_ERROR_METHOD_NOT_ALLOWED;
import static org.restlet.data.Status.CLIENT_ERROR_REQUESTED_RANGE_NOT_SATISFIABLE;
import static org.restlet.engine.header.HeaderConstants.ATTRIBUTE_RANGE_COMPLETE_LENGTH;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCEPT;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCEPT_CHARSET;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCEPT_ENCODING;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCEPT_LANGUAGE;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCEPT_PATCH;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCEPT_RANGES;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCESS_CONTROL_ALLOW_CREDENTIALS;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCESS_CONTROL_ALLOW_HEADERS;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCESS_CONTROL_ALLOW_METHODS;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCESS_CONTROL_ALLOW_ORIGIN;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCESS_CONTROL_EXPOSE_HEADERS;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCESS_CONTROL_MAX_AGE;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCESS_CONTROL_REQUEST_HEADERS;
import static org.restlet.engine.header.HeaderConstants.HEADER_ACCESS_CONTROL_REQUEST_METHOD;
import static org.restlet.engine.header.HeaderConstants.HEADER_AGE;
import static org.restlet.engine.header.HeaderConstants.HEADER_ALLOW;
import static org.restlet.engine.header.HeaderConstants.HEADER_AUTHENTICATION_INFO;
import static org.restlet.engine.header.HeaderConstants.HEADER_AUTHORIZATION;
import static org.restlet.engine.header.HeaderConstants.HEADER_CACHE_CONTROL;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONNECTION;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONTENT_DISPOSITION;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONTENT_ENCODING;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONTENT_LANGUAGE;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONTENT_LENGTH;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONTENT_LOCATION;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONTENT_MD5;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONTENT_RANGE;
import static org.restlet.engine.header.HeaderConstants.HEADER_CONTENT_TYPE;
import static org.restlet.engine.header.HeaderConstants.HEADER_COOKIE;
import static org.restlet.engine.header.HeaderConstants.HEADER_DATE;
import static org.restlet.engine.header.HeaderConstants.HEADER_ETAG;
import static org.restlet.engine.header.HeaderConstants.HEADER_EXPECT;
import static org.restlet.engine.header.HeaderConstants.HEADER_EXPIRES;
import static org.restlet.engine.header.HeaderConstants.HEADER_FROM;
import static org.restlet.engine.header.HeaderConstants.HEADER_HOST;
import static org.restlet.engine.header.HeaderConstants.HEADER_IF_MATCH;
import static org.restlet.engine.header.HeaderConstants.HEADER_IF_MODIFIED_SINCE;
import static org.restlet.engine.header.HeaderConstants.HEADER_IF_NONE_MATCH;
import static org.restlet.engine.header.HeaderConstants.HEADER_IF_RANGE;
import static org.restlet.engine.header.HeaderConstants.HEADER_IF_UNMODIFIED_SINCE;
import static org.restlet.engine.header.HeaderConstants.HEADER_LAST_MODIFIED;
import static org.restlet.engine.header.HeaderConstants.HEADER_LOCATION;
import static org.restlet.engine.header.HeaderConstants.HEADER_MAX_FORWARDS;
import static org.restlet.engine.header.HeaderConstants.HEADER_PRAGMA;
import static org.restlet.engine.header.HeaderConstants.HEADER_PROXY_AUTHENTICATE;
import static org.restlet.engine.header.HeaderConstants.HEADER_PROXY_AUTHORIZATION;
import static org.restlet.engine.header.HeaderConstants.HEADER_RANGE;
import static org.restlet.engine.header.HeaderConstants.HEADER_REFERRER;
import static org.restlet.engine.header.HeaderConstants.HEADER_RETRY_AFTER;
import static org.restlet.engine.header.HeaderConstants.HEADER_SERVER;
import static org.restlet.engine.header.HeaderConstants.HEADER_SET_COOKIE;
import static org.restlet.engine.header.HeaderConstants.HEADER_TRAILER;
import static org.restlet.engine.header.HeaderConstants.HEADER_TRANSFER_ENCODING;
import static org.restlet.engine.header.HeaderConstants.HEADER_TRANSFER_EXTENSION;
import static org.restlet.engine.header.HeaderConstants.HEADER_UPGRADE;
import static org.restlet.engine.header.HeaderConstants.HEADER_USER_AGENT;
import static org.restlet.engine.header.HeaderConstants.HEADER_VARY;
import static org.restlet.engine.header.HeaderConstants.HEADER_VIA;
import static org.restlet.engine.header.HeaderConstants.HEADER_WARNING;
import static org.restlet.engine.header.HeaderConstants.HEADER_WWW_AUTHENTICATE;
import static org.restlet.engine.util.StringUtils.isNullOrEmpty;
import static org.restlet.representation.Representation.UNKNOWN_SIZE;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Message;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.ChallengeRequest;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ClientInfo;
import org.restlet.data.Conditions;
import org.restlet.data.CookieSetting;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Range;
import org.restlet.data.Reference;
import org.restlet.data.Tag;
import org.restlet.engine.Engine;
import org.restlet.engine.security.AuthenticatorUtils;
import org.restlet.engine.util.CaseInsensitiveHashSet;
import org.restlet.engine.util.DateUtils;
import org.restlet.engine.util.StringUtils;
import org.restlet.representation.EmptyRepresentation;
import org.restlet.representation.Representation;
import org.restlet.util.Series;

/**
 * HTTP-style header utilities.
 *
 * @author Jerome Louvel
 */
public class HeaderUtils {

    /** Standard set of headers that cannot be modified. */
    private static final Set<String> STANDARD_HEADERS =
            Collections.unmodifiableSet(
                    new CaseInsensitiveHashSet(
                            Arrays.asList(
                                    HEADER_ACCESS_CONTROL_ALLOW_CREDENTIALS,
                                    HEADER_ACCESS_CONTROL_ALLOW_HEADERS,
                                    HEADER_ACCESS_CONTROL_ALLOW_METHODS,
                                    HEADER_ACCESS_CONTROL_ALLOW_ORIGIN,
                                    HEADER_ACCESS_CONTROL_EXPOSE_HEADERS,
                                    HEADER_ACCESS_CONTROL_MAX_AGE,
                                    HEADER_ACCESS_CONTROL_REQUEST_HEADERS,
                                    HEADER_ACCESS_CONTROL_REQUEST_METHOD,
                                    HEADER_ACCEPT,
                                    HEADER_ACCEPT_CHARSET,
                                    HEADER_ACCEPT_ENCODING,
                                    HEADER_ACCEPT_LANGUAGE,
                                    HEADER_ACCEPT_PATCH,
                                    HEADER_ACCEPT_RANGES,
                                    HEADER_AGE,
                                    HEADER_ALLOW,
                                    HEADER_AUTHENTICATION_INFO,
                                    HEADER_AUTHORIZATION,
                                    HEADER_CACHE_CONTROL,
                                    HEADER_CONNECTION,
                                    HEADER_CONTENT_DISPOSITION,
                                    HEADER_CONTENT_ENCODING,
                                    HEADER_CONTENT_LANGUAGE,
                                    HEADER_CONTENT_LENGTH,
                                    HEADER_CONTENT_LOCATION,
                                    HEADER_CONTENT_MD5,
                                    HEADER_CONTENT_RANGE,
                                    HEADER_CONTENT_TYPE,
                                    HEADER_COOKIE,
                                    HEADER_DATE,
                                    HEADER_ETAG,
                                    HEADER_EXPECT,
                                    HEADER_EXPIRES,
                                    HEADER_FROM,
                                    HEADER_HOST,
                                    HEADER_IF_MATCH,
                                    HEADER_IF_MODIFIED_SINCE,
                                    HEADER_IF_NONE_MATCH,
                                    HEADER_IF_RANGE,
                                    HEADER_IF_UNMODIFIED_SINCE,
                                    HEADER_LAST_MODIFIED,
                                    HEADER_LOCATION,
                                    HEADER_MAX_FORWARDS,
                                    HEADER_PROXY_AUTHENTICATE,
                                    HEADER_PROXY_AUTHORIZATION,
                                    HEADER_RANGE,
                                    HEADER_REFERRER,
                                    HEADER_RETRY_AFTER,
                                    HEADER_SERVER,
                                    HEADER_SET_COOKIE,
                                    HEADER_USER_AGENT,
                                    HEADER_VARY,
                                    HEADER_VIA,
                                    HEADER_WARNING,
                                    HEADER_WWW_AUTHENTICATE)));

    /** Set of unsupported headers that will be covered in future versions. */
    private static final Set<String> UNSUPPORTED_STANDARD_HEADERS =
            Collections.unmodifiableSet(
                    new CaseInsensitiveHashSet(
                            Arrays.asList(
                                    HEADER_PRAGMA,
                                    HEADER_TRAILER,
                                    HEADER_TRANSFER_ENCODING,
                                    HEADER_TRANSFER_EXTENSION,
                                    HEADER_UPGRADE)));

    /**
     * Map of handlers that update a response for a specific header. More efficient than an if/else
     * lookup.
     */
    private static final Map<String, HeaderHandler> RESPONSE_HEADER_HANDLERS;

    /**
     * Map of handlers that update a representation for a specific header. More efficient than an
     * if/else lookup.
     */
    private static final Map<String, RepresentationHeaderHandler> REPRESENTATION_HEADER_HANDLERS;

    static {
        RESPONSE_HEADER_HANDLERS =
                Map.ofEntries(
                        Map.entry(
                                HEADER_LOCATION.toLowerCase(),
                                (h, r, all) -> r.setLocationRef(h.getValue())),
                        Map.entry(
                                HEADER_AGE.toLowerCase(),
                                (h, r, all) -> {
                                    try {
                                        r.setAge(Integer.parseInt(h.getValue()));
                                    } catch (NumberFormatException nfe) {
                                        Context.getCurrentLogger()
                                                .log(
                                                        Level.WARNING,
                                                        nfe,
                                                        () ->
                                                                "Error during Age header parsing. Header: "
                                                                        + h.getValue());
                                    }
                                }),
                        Map.entry(
                                HEADER_DATE.toLowerCase(),
                                (h, r, all) -> {
                                    Date date = DateUtils.parse(h.getValue());
                                    r.setDate(date != null ? date : new Date());
                                }),
                        Map.entry(
                                HEADER_RETRY_AFTER.toLowerCase(),
                                (h, r, all) -> {
                                    Date retryAfter = DateUtils.parse(h.getValue());

                                    if (retryAfter == null) {
                                        // The date might be expressed as a number of seconds
                                        try {
                                            int retryAfterSecs =
                                                    (int) Double.parseDouble(h.getValue());
                                            java.util.Calendar calendar =
                                                    java.util.Calendar.getInstance();
                                            calendar.add(java.util.Calendar.SECOND, retryAfterSecs);
                                            retryAfter = calendar.getTime();
                                        } catch (NumberFormatException nfe) {
                                            Context.getCurrentLogger()
                                                    .log(
                                                            Level.WARNING,
                                                            nfe,
                                                            () ->
                                                                    "Error during Retry-After header parsing. Header: "
                                                                            + h.getValue());
                                        }
                                    }

                                    r.setRetryAfter(retryAfter);
                                }),
                        Map.entry(
                                HEADER_SET_COOKIE.toLowerCase(),
                                (h, r, all) -> {
                                    try {
                                        CookieSettingReader cr =
                                                new CookieSettingReader(h.getValue());
                                        r.getCookieSettings().add(cr.readValue());
                                    } catch (Exception e) {
                                        Context.getCurrentLogger()
                                                .log(
                                                        Level.WARNING,
                                                        e,
                                                        () ->
                                                                "Error during cookie setting parsing. Header: "
                                                                        + h.getValue());
                                    }
                                }),
                        Map.entry(
                                HEADER_WWW_AUTHENTICATE.toLowerCase(),
                                (h, r, all) ->
                                        r.getChallengeRequests()
                                                .addAll(
                                                        AuthenticatorUtils.parseRequest(
                                                                r, h.getValue(), all))),
                        Map.entry(
                                HEADER_PROXY_AUTHENTICATE.toLowerCase(),
                                (h, r, all) ->
                                        r.getProxyChallengeRequests()
                                                .addAll(
                                                        AuthenticatorUtils.parseRequest(
                                                                r, h.getValue(), all))),
                        Map.entry(
                                HEADER_AUTHENTICATION_INFO.toLowerCase(),
                                (h, r, all) ->
                                        r.setAuthenticationInfo(
                                                AuthenticatorUtils.parseAuthenticationInfo(
                                                        h.getValue()))),
                        Map.entry(
                                HEADER_SERVER.toLowerCase(),
                                (h, r, all) -> r.getServerInfo().setAgent(h.getValue())),
                        Map.entry(
                                HEADER_ALLOW.toLowerCase(),
                                (h, r, all) -> MethodReader.addValues(h, r.getAllowedMethods())),
                        Map.entry(
                                HEADER_VARY.toLowerCase(),
                                (h, r, all) -> DimensionReader.addValues(h, r.getDimensions())),
                        Map.entry(
                                HEADER_VIA.toLowerCase(),
                                (h, r, all) ->
                                        RecipientInfoReader.addValues(h, r.getRecipientsInfo())),
                        Map.entry(HEADER_WARNING.toLowerCase(), (h, r, all) -> readWarnings(h, r)),
                        Map.entry(
                                HEADER_CACHE_CONTROL.toLowerCase(),
                                (h, r, all) ->
                                        CacheDirectiveReader.addValues(h, r.getCacheDirectives())),
                        Map.entry(
                                HEADER_ACCEPT_RANGES.toLowerCase(),
                                (h, r, all) -> {
                                    TokenReader tr = new TokenReader(h.getValue());
                                    r.getServerInfo()
                                            .setAcceptingRanges(
                                                    tr.readValues().contains(RANGE_BYTES_UNIT));
                                }),
                        Map.entry(
                                HEADER_ACCESS_CONTROL_ALLOW_CREDENTIALS.toLowerCase(),
                                (h, r, all) ->
                                        r.setAccessControlAllowCredentials(
                                                parseBoolean(h.getValue()))),
                        Map.entry(
                                HEADER_ACCESS_CONTROL_ALLOW_HEADERS.toLowerCase(),
                                (h, r, all) ->
                                        StringReader.addValues(
                                                h, r.getAccessControlAllowHeaders())),
                        Map.entry(
                                HEADER_ACCESS_CONTROL_ALLOW_ORIGIN.toLowerCase(),
                                (h, r, all) -> r.setAccessControlAllowOrigin(h.getValue())),
                        Map.entry(
                                HEADER_ACCESS_CONTROL_ALLOW_METHODS.toLowerCase(),
                                (h, r, all) ->
                                        MethodReader.addValues(
                                                h, r.getAccessControlAllowMethods())),
                        Map.entry(
                                HEADER_ACCESS_CONTROL_MAX_AGE.toLowerCase(),
                                (h, r, all) ->
                                        r.setAccessControlMaxAge(Integer.parseInt(h.getValue()))));

        REPRESENTATION_HEADER_HANDLERS =
                Map.ofEntries(
                        Map.entry(
                                HEADER_CONTENT_TYPE.toLowerCase(),
                                (h, r) -> {
                                    ContentType contentType = new ContentType(h.getValue());
                                    r.setMediaType(contentType.getMediaType());

                                    if ((r.getCharacterSet() == null)
                                            || (contentType.getCharacterSet() != null)) {
                                        r.setCharacterSet(contentType.getCharacterSet());
                                    }
                                }),
                        Map.entry(HEADER_CONTENT_LENGTH.toLowerCase(), (h, r) -> {}),
                        Map.entry(
                                HEADER_EXPIRES.toLowerCase(),
                                (h, r) ->
                                        r.setExpirationDate(
                                                HeaderReader.readDate(h.getValue(), false))),
                        Map.entry(
                                HEADER_CONTENT_ENCODING.toLowerCase(),
                                (h, r) ->
                                        new EncodingReader(h.getValue())
                                                .addValues(r.getEncodings())),
                        Map.entry(
                                HEADER_CONTENT_LANGUAGE.toLowerCase(),
                                (h, r) ->
                                        new LanguageReader(h.getValue())
                                                .addValues(r.getLanguages())),
                        Map.entry(
                                HEADER_LAST_MODIFIED.toLowerCase(),
                                (h, r) ->
                                        r.setModificationDate(
                                                HeaderReader.readDate(h.getValue(), false))),
                        Map.entry(
                                HEADER_ETAG.toLowerCase(),
                                (h, r) -> r.setTag(Tag.parse(h.getValue()))),
                        Map.entry(
                                HEADER_CONTENT_LOCATION.toLowerCase(),
                                (h, r) -> r.setLocationRef(h.getValue())),
                        Map.entry(
                                HEADER_CONTENT_DISPOSITION.toLowerCase(),
                                (h, r) -> {
                                    try {
                                        r.setDisposition(
                                                new DispositionReader(h.getValue()).readValue());
                                    } catch (IOException ioe) {
                                        Context.getCurrentLogger()
                                                .log(
                                                        Level.WARNING,
                                                        ioe,
                                                        () ->
                                                                "Error during Content-Disposition header parsing. Header: "
                                                                        + h.getValue());
                                    }
                                }),
                        Map.entry(
                                HEADER_CONTENT_RANGE.toLowerCase(),
                                (h, r) -> RangeReader.update(h.getValue(), r)),
                        Map.entry(
                                HEADER_CONTENT_MD5.toLowerCase(),
                                (h, r) -> {
                                    // Since an MD5 hash is 128 bits long, its base64 encoding
                                    // is 22 bytes if unpadded, or 24 bytes if padded. If the
                                    // header value is unpadded, append two base64 padding
                                    // characters ("==") before passing the value to
                                    // Base64.decode(), which requires its input argument's
                                    // length to be a multiple of four.
                                    String base64hash = h.getValue();
                                    if (base64hash.length() == 22) {
                                        base64hash += "==";
                                    }
                                    r.setDigest(
                                            new org.restlet.data.Digest(
                                                    org.restlet.data.Digest.ALGORITHM_MD5,
                                                    java.util.Base64.getDecoder()
                                                            .decode(base64hash)));
                                }));
    }

    /**
     * Adds the entity headers based on the {@link Representation} to the {@link Series}.
     *
     * @param entity The source entity {@link Representation}.
     * @param headers The target headers {@link Series}.
     */
    public static void addEntityHeaders(Representation entity, Series<Header> headers) {
        addEntityContentLengthHeader(entity, headers);

        if (entity != null) {
            addEntityContentHeaders(entity, headers);
            addEntityMetadataHeaders(entity, headers);
        }
    }

    private static void addEntityContentHeaders(
            final Representation entity, final Series<Header> headers) {
        addHeader(HEADER_CONTENT_ENCODING, EncodingWriter.write(entity.getEncodings()), headers);
        addHeader(HEADER_CONTENT_LANGUAGE, LanguageWriter.write(entity.getLanguages()), headers);

        if (entity.getLocationRef() != null) {
            addHeader(
                    HEADER_CONTENT_LOCATION,
                    entity.getLocationRef().getTargetRef().toString(),
                    headers);
        }

        if (entity.getDigest() != null && ALGORITHM_MD5.equals(entity.getDigest().getAlgorithm())) {
            addHeader(
                    HEADER_CONTENT_MD5,
                    new String(java.util.Base64.getEncoder().encode(entity.getDigest().getValue())),
                    headers);
        }

        if (entity.getRange() != null) {
            Range range = entity.getRange();
            if (isBytesRange(range)) {
                addHeader(
                        HEADER_CONTENT_RANGE, RangeWriter.write(range, entity.getSize()), headers);
            } else {
                addHeader(
                        HEADER_CONTENT_RANGE,
                        RangeWriter.write(range, range.getInstanceSize()),
                        headers);
            }
        }

        if (entity.getMediaType() != null) {
            addHeader(HEADER_CONTENT_TYPE, ContentType.writeHeader(entity), headers);
        }

        if (entity.getDisposition() != null
                && !TYPE_NONE.equals(entity.getDisposition().getType())) {
            addHeader(
                    HEADER_CONTENT_DISPOSITION,
                    DispositionWriter.write(entity.getDisposition()),
                    headers);
        }
    }

    private static void addEntityMetadataHeaders(
            final Representation entity, final Series<Header> headers) {
        if (entity.getExpirationDate() != null) {
            addHeader(HEADER_EXPIRES, DateWriter.write(entity.getExpirationDate()), headers);
        }

        if (entity.getModificationDate() != null) {
            addHeader(
                    HEADER_LAST_MODIFIED, DateWriter.write(entity.getModificationDate()), headers);
        }

        if (entity.getTag() != null) {
            addHeader(HEADER_ETAG, TagWriter.write(entity.getTag()), headers);
        }
    }

    private static void addEntityContentLengthHeader(
            final Representation entity, final Series<Header> headers) {
        if (entity == null || !entity.isAvailable()) {
            addHeader(HEADER_CONTENT_LENGTH, "0", headers);
        } else if (entity.getAvailableSize() != UNKNOWN_SIZE) {
            addHeader(HEADER_CONTENT_LENGTH, Long.toString(entity.getAvailableSize()), headers);
        }
    }

    /**
     * Adds the headers set through {@link Message#getHeaders()}. A header whose name is mapped by
     * the Restlet API replaces the values already written for that name, whatever the name.
     *
     * @param existingHeaders The headers to update.
     * @param additionalHeaders The headers to add.
     */
    public static void addUserExtensionHeaders(
            Series<Header> existingHeaders, Series<Header> additionalHeaders) {
        addUserExtensionHeaders(existingHeaders, additionalHeaders, Set.of());
    }

    /**
     * Adds the headers set through {@link Message#getHeaders()}, except the ones that the caller
     * manages itself. The framework lets the user set every header, but a connector knows what its
     * protocol requires: it hands the names that it manages, and a value set by the user for one of
     * them is ignored, with a FINE log.
     *
     * @param existingHeaders The headers to update.
     * @param additionalHeaders The headers to add.
     * @param ignoredNames The lower-case names of the headers that the caller manages itself.
     */
    public static void addUserExtensionHeaders(
            Series<Header> existingHeaders,
            Series<Header> additionalHeaders,
            Set<String> ignoredNames) {
        if (additionalHeaders != null) {
            Set<String> replaced = new HashSet<>();

            for (Header param : additionalHeaders) {
                String name = param.getName();

                if (ignoredNames.contains(name.toLowerCase(Locale.ROOT))) {
                    Context.getCurrentLogger()
                            .log(
                                    FINE,
                                    "The header \"{0}\" set with getHeaders() is ignored: the connector manages it itself.",
                                    name);
                } else if (STANDARD_HEADERS.contains(name)) {
                    replaceStandardHeader(existingHeaders, param, replaced);
                } else if (UNSUPPORTED_STANDARD_HEADERS.contains(name)) {
                    Context.getCurrentLogger()
                            .log(
                                    WARNING,
                                    "Addition of the standard header \"{0}\" is discouraged as a future version of the Restlet API will directly support it.",
                                    name);
                    existingHeaders.add(param);
                } else {
                    existingHeaders.add(param);
                }
            }
        }
    }

    /** The first value of a name replaces the values already written for it. */
    private static void replaceStandardHeader(
            Series<Header> existingHeaders, Header header, Set<String> replaced) {
        if (replaced.add(header.getName().toLowerCase(Locale.ROOT))
                && existingHeaders.removeAll(header.getName(), true)) {
            Context.getCurrentLogger()
                    .log(
                            FINE,
                            "The header \"{0}\" set with getHeaders() replaces the one of the Restlet API.",
                            header.getName());
        }

        existingHeaders.add(header);
    }

    /**
     * Indicates if a header was set through {@link Message#getHeaders()}, whatever the case of its
     * name.
     */
    private static boolean hasUserHeader(Message message, String name) {
        return message.getHeaders().getFirst(name, true) != null;
    }

    /**
     * Adds the general headers from the {@link Message} to the {@link Series}.
     *
     * @param message The source {@link Message}.
     * @param headers The target headers {@link Series}.
     */
    public static void addGeneralHeaders(Message message, Series<Header> headers) {
        addHeader(
                HEADER_CACHE_CONTROL,
                CacheDirectiveWriter.write(message.getCacheDirectives()),
                headers);

        if (message.getDate() == null) {
            message.setDate(new Date());
        }

        addHeader(HEADER_DATE, DateWriter.write(message.getDate()), headers);

        addHeader(HEADER_VIA, RecipientInfoWriter.write(message.getRecipientsInfo()), headers);

        addWarningHeader(message, headers);
    }

    /** Reads the obsolete "Warning" header (RFC 9111, section 5.5), still supported. */
    @SuppressWarnings("deprecation")
    private static void readWarnings(Header header, Response response) {
        WarningReader.addValues(header, response.getWarnings());
    }

    /** Writes the obsolete "Warning" header (RFC 9111, section 5.5), still supported. */
    @SuppressWarnings("deprecation")
    private static void addWarningHeader(Message message, Series<Header> headers) {
        addHeader(HEADER_WARNING, WarningWriter.write(message.getWarnings()), headers);
    }

    /**
     * Adds a header to the given list. Checks for exceptions and logs them.
     *
     * @param headerName The header name.
     * @param headerValue The header value.
     * @param headers The list of headers.
     */
    public static void addHeader(String headerName, String headerValue, Series<Header> headers) {
        if (headerName != null && !isNullOrEmpty(headerValue)) {
            try {
                headers.add(headerName, headerValue);
            } catch (Exception exception) {
                Context.getCurrentLogger()
                        .log(
                                Level.WARNING,
                                exception,
                                () -> "Unable to format the " + headerName + " header");
            }
        }
    }

    /**
     * Adds the entity headers based on the {@link Representation} to the {@link Series} when a 304
     * (Not Modified) status is returned: the entity tag, the content location and the expiration
     * date, which RFC 9110 section 15.4.5 requires when a 200 would have carried them. The other
     * entity headers are not sent.
     *
     * @param entity The source entity {@link Representation}.
     * @param headers The target headers {@link Series}.
     */
    public static void addNotModifiedEntityHeaders(Representation entity, Series<Header> headers) {
        if (entity != null) {
            if (entity.getTag() != null) {
                addHeader(HEADER_ETAG, TagWriter.write(entity.getTag()), headers);
            }

            if (entity.getLocationRef() != null) {
                addHeader(
                        HEADER_CONTENT_LOCATION,
                        entity.getLocationRef().getTargetRef().toString(),
                        headers);
            }

            if (entity.getExpirationDate() != null) {
                addHeader(HEADER_EXPIRES, DateWriter.write(entity.getExpirationDate()), headers);
            }
        }
    }

    /**
     * Adds the headers based on the {@link Request} to the given {@link Series} .
     *
     * @param request The {@link Request} to copy the headers from.
     * @param headers The {@link Series} to copy the headers to.
     */
    public static void addRequestHeaders(Request request, Series<Header> headers) {
        addRequestHeaders(request, headers, Set.of());
    }

    /**
     * Adds the headers based on the {@link Request} to the given {@link Series}, except the headers
     * set through {@link Message#getHeaders()} that the caller manages itself.
     *
     * @param request The {@link Request} to copy the headers from.
     * @param headers The {@link Series} to copy the headers to.
     * @param ignoredNames The lower-case names of the user headers that the caller manages itself.
     * @see #addUserExtensionHeaders(Series, Series, Set)
     */
    public static void addRequestHeaders(
            Request request, Series<Header> headers, Set<String> ignoredNames) {
        ClientInfo clientInfo = request.getClientInfo();

        addRequestPreferencesHeaders(clientInfo, headers);

        if (!clientInfo.getExpectations().isEmpty()) {
            addHeader(
                    HEADER_EXPECT, ExpectationWriter.write(clientInfo.getExpectations()), headers);
        }

        if (clientInfo.getFrom() != null) {
            addHeader(HEADER_FROM, request.getClientInfo().getFrom(), headers);
        }

        addRequestHostHeader(request, headers);

        addRequestConditionsHeaders(request.getConditions(), headers);

        if (request.getMaxForwards() > -1) {
            addHeader(HEADER_MAX_FORWARDS, Integer.toString(request.getMaxForwards()), headers);
        }

        if (!request.getRanges().isEmpty()) {
            addHeader(HEADER_RANGE, RangeWriter.write(request.getRanges()), headers);
        }

        if (request.getReferrerRef() != null) {
            addHeader(HEADER_REFERRER, request.getReferrerRef().toString(), headers);
        }

        if (request.getClientInfo().getAgent() != null) {
            addHeader(HEADER_USER_AGENT, request.getClientInfo().getAgent(), headers);
        } else {
            addHeader(HEADER_USER_AGENT, Engine.VERSION_HEADER, headers);
        }

        // CORS headers
        addRequestCorsHeaders(request, headers);

        // ----------------------------------
        // 3) Add supported extension headers
        // ----------------------------------

        if (!request.getCookies().isEmpty()) {
            addHeader(HEADER_COOKIE, CookieWriter.write(request.getCookies()), headers);
        }

        // -------------------------------------
        // 4) Add user-defined extension headers
        // -------------------------------------
        addUserExtensionHeaders(headers, request.getHeaders(), ignoredNames);

        // ---------------------------------------
        // 5) Add authorization headers at the end
        // ---------------------------------------

        // Add the security headers. NOTE: This must stay at the end because
        // the AWS challenge scheme requires access to all HTTP headers
        addRequestAuthorizationHeaders(request, headers);
    }

    private static void addRequestAuthorizationHeaders(
            final Request request, final Series<Header> headers) {
        ChallengeResponse challengeResponse = request.getChallengeResponse();

        if (challengeResponse != null && !hasUserHeader(request, HEADER_AUTHORIZATION)) {
            String authHeader =
                    AuthenticatorUtils.formatResponse(challengeResponse, request, headers);

            if (authHeader != null) {
                addHeader(HEADER_AUTHORIZATION, authHeader, headers);
            }
        }

        ChallengeResponse proxyChallengeResponse = request.getProxyChallengeResponse();

        if (proxyChallengeResponse != null && !hasUserHeader(request, HEADER_PROXY_AUTHORIZATION)) {
            String authHeader =
                    AuthenticatorUtils.formatResponse(proxyChallengeResponse, request, headers);

            if (authHeader != null) {
                addHeader(HEADER_PROXY_AUTHORIZATION, authHeader, headers);
            }
        }
    }

    private static void addRequestConditionsHeaders(
            final Conditions conditions, final Series<Header> headers) {
        addHeader(HEADER_IF_MATCH, TagWriter.write(conditions.getMatch()), headers);
        addHeader(HEADER_IF_NONE_MATCH, TagWriter.write(conditions.getNoneMatch()), headers);

        if (conditions.getModifiedSince() != null) {
            addHeader(
                    HEADER_IF_MODIFIED_SINCE,
                    DateWriter.write(conditions.getModifiedSince()),
                    headers);
        }

        if (conditions.getRangeTag() != null && conditions.getRangeDate() != null) {
            Context.getCurrentLogger()
                    .log(
                            WARNING,
                            "Unable to format the HTTP If-Range header due to the presence of both entity tag and modification date.");
        } else if (conditions.getRangeTag() != null) {
            addHeader(HEADER_IF_RANGE, TagWriter.write(conditions.getRangeTag()), headers);
        } else if (conditions.getRangeDate() != null) {
            addHeader(HEADER_IF_RANGE, DateWriter.write(conditions.getRangeDate()), headers);
        }

        if (conditions.getUnmodifiedSince() != null) {
            addHeader(
                    HEADER_IF_UNMODIFIED_SINCE,
                    DateWriter.write(conditions.getUnmodifiedSince()),
                    headers);
        }
    }

    private static void addRequestCorsHeaders(final Request request, final Series<Header> headers) {
        if (request.getAccessControlRequestHeaders() != null) {
            addHeader(
                    HEADER_ACCESS_CONTROL_REQUEST_HEADERS,
                    StringWriter.write(request.getAccessControlRequestHeaders()),
                    headers);
        }

        if (request.getAccessControlRequestMethod() != null) {
            addHeader(
                    HEADER_ACCESS_CONTROL_REQUEST_METHOD,
                    request.getAccessControlRequestMethod().getName(),
                    headers);
        }
    }

    private static void addRequestHostHeader(final Request request, final Series<Header> headers) {
        // Manually add the host name and port when it is potentially
        // different from the one specified in the target resource reference.
        Reference hostRef =
                (request.getResourceRef().getBaseRef() != null)
                        ? request.getResourceRef().getBaseRef()
                        : request.getResourceRef();

        if (hostRef.getHostDomain() != null) {
            String host = hostRef.getHostDomain();
            int hostRefPortValue = hostRef.getHostPort();

            if ((hostRefPortValue != -1)
                    && (hostRefPortValue != request.getProtocol().getDefaultPort())) {
                host = host + ':' + hostRefPortValue;
            }

            addHeader(HEADER_HOST, host, headers);
        }
    }

    private static void addRequestPreferencesHeaders(
            final ClientInfo clientInfo, final Series<Header> headers) {
        if (!clientInfo.getAcceptedMediaTypes().isEmpty()) {
            addHeader(
                    HEADER_ACCEPT,
                    PreferenceWriter.write(clientInfo.getAcceptedMediaTypes()),
                    headers);
        } else {
            addHeader(HEADER_ACCEPT, MediaType.ALL.getName(), headers);
        }

        if (!clientInfo.getAcceptedCharacterSets().isEmpty()) {
            addHeader(
                    HEADER_ACCEPT_CHARSET,
                    PreferenceWriter.write(clientInfo.getAcceptedCharacterSets()),
                    headers);
        }

        if (!clientInfo.getAcceptedEncodings().isEmpty()) {
            addHeader(
                    HEADER_ACCEPT_ENCODING,
                    PreferenceWriter.write(clientInfo.getAcceptedEncodings()),
                    headers);
        }

        if (!clientInfo.getAcceptedLanguages().isEmpty()) {
            addHeader(
                    HEADER_ACCEPT_LANGUAGE,
                    PreferenceWriter.write(clientInfo.getAcceptedLanguages()),
                    headers);
        }

        if (!clientInfo.getAcceptedPatches().isEmpty()) {
            addHeader(
                    HEADER_ACCEPT_PATCH,
                    PreferenceWriter.write(clientInfo.getAcceptedPatches()),
                    headers);
        }

        if (!clientInfo.getExpectations().isEmpty()) {
            addHeader(
                    HEADER_ACCEPT_ENCODING,
                    PreferenceWriter.write(clientInfo.getAcceptedEncodings()),
                    headers);
        }
    }

    /**
     * Adds the headers based on the {@link Response} to the given {@link Series}.
     *
     * @param response The {@link Response} to copy the headers from.
     * @param headers The {@link Series} to copy the headers to.
     */
    public static void addResponseHeaders(Response response, Series<Header> headers) {
        addResponseHeaders(response, headers, Set.of());
    }

    /**
     * Adds the headers based on the {@link Response} to the given {@link Series}, except the
     * headers set through {@link Message#getHeaders()} that the caller manages itself.
     *
     * @param response The {@link Response} to copy the headers from.
     * @param headers The {@link Series} to copy the headers to.
     * @param ignoredNames The lower-case names of the user headers that the caller manages itself.
     * @see #addUserExtensionHeaders(Series, Series, Set)
     */
    public static void addResponseHeaders(
            Response response, Series<Header> headers, Set<String> ignoredNames) {
        addResponseServerMetadataHeaders(response, headers);
        addUnsatisfiedRangeHeader(response, headers);

        if (CLIENT_ERROR_METHOD_NOT_ALLOWED.equals(response.getStatus())
                || OPTIONS.equals(response.getRequest().getMethod())) {
            addHeader(HEADER_ALLOW, MethodWriter.write(response.getAllowedMethods()), headers);
        }

        if (response.getLocationRef() != null) {
            // The location header must contain an absolute URI.
            addHeader(
                    HEADER_LOCATION, response.getLocationRef().getTargetRef().toString(), headers);
        }

        addResponseProxyHeaders(response, headers);

        if (response.getRetryAfter() != null) {
            addHeader(HEADER_RETRY_AFTER, DateWriter.write(response.getRetryAfter()), headers);
        }

        // Send the "Vary" header only to none-MSIE user agents as MSIE seems
        // to partially and badly support this header (cf. issue 261).
        if (!((response.getRequest().getClientInfo().getAgent() != null)
                && response.getRequest().getClientInfo().getAgent().contains("MSIE"))) {
            // Add the "Vary" header if content negotiation was used
            addHeader(HEADER_VARY, DimensionWriter.write(response.getDimensions()), headers);
        }

        // Set the security data
        addResponseSecurityHeaders(response, headers);

        // CORS headers
        addResponseCorsHeaders(response, headers);

        // ----------------------------------
        // 3) Add supported extension headers
        // ----------------------------------

        addExtensionHeaders(response, headers);

        // -------------------------------------
        // 4) Add user-defined extension headers
        // -------------------------------------

        addUserExtensionHeaders(headers, response.getHeaders(), ignoredNames);
    }

    /**
     * Adds the "Content-Range: bytes *&#47;length" header of a 416 (Range Not Satisfiable) response
     * (RFC 9110 section 14.4), when the complete length was set by the range filter.
     */
    private static void addUnsatisfiedRangeHeader(Response response, Series<Header> headers) {
        if (CLIENT_ERROR_REQUESTED_RANGE_NOT_SATISFIABLE.equals(response.getStatus())
                && response.getAttributes().get(ATTRIBUTE_RANGE_COMPLETE_LENGTH)
                        instanceof Long completeLength) {
            addHeader(
                    HEADER_CONTENT_RANGE,
                    RangeWriter.writeUnsatisfied(RANGE_BYTES_UNIT, completeLength),
                    headers);
        }
    }

    private static void addResponseServerMetadataHeaders(
            final Response response, final Series<Header> headers) {
        if (response.getServerInfo().isAcceptingRanges()) {
            addHeader(HEADER_ACCEPT_RANGES, RANGE_BYTES_UNIT, headers);
        }
        if ((response.getServerInfo() != null) && (response.getServerInfo().getAgent() != null)) {
            addHeader(HEADER_SERVER, response.getServerInfo().getAgent(), headers);
        } else {
            addHeader(HEADER_SERVER, Engine.VERSION_HEADER, headers);
        }
    }

    private static void addResponseProxyHeaders(
            final Response response, final Series<Header> headers) {
        if (response.getAge() > 0) {
            addHeader(HEADER_AGE, Integer.toString(response.getAge()), headers);
        }

        if (response.getProxyChallengeRequests() != null) {
            for (ChallengeRequest challengeRequest : response.getProxyChallengeRequests()) {
                addHeader(
                        HEADER_PROXY_AUTHENTICATE,
                        AuthenticatorUtils.formatRequest(challengeRequest, response, headers),
                        headers);
            }
        }
    }

    private static void addResponseSecurityHeaders(
            final Response response, final Series<Header> headers) {
        if (response.getChallengeRequests() != null) {
            for (ChallengeRequest challengeRequest : response.getChallengeRequests()) {
                addHeader(
                        HEADER_WWW_AUTHENTICATE,
                        AuthenticatorUtils.formatRequest(challengeRequest, response, headers),
                        headers);
            }
        }
    }

    private static void addExtensionHeaders(final Response response, final Series<Header> headers) {
        // Add the Authentication-Info header
        if (response.getAuthenticationInfo() != null) {
            addHeader(
                    HEADER_AUTHENTICATION_INFO,
                    AuthenticatorUtils.formatAuthenticationInfo(response.getAuthenticationInfo()),
                    headers);
        }

        // Cookie-settings should be written in a single header, but Web
        // browsers do not seem to support it.
        for (CookieSetting cookieSetting : response.getCookieSettings()) {
            addHeader(HEADER_SET_COOKIE, CookieSettingWriter.write(cookieSetting), headers);
        }
    }

    private static void addResponseCorsHeaders(
            final Response response, final Series<Header> headers) {
        if (response.getAccessControlAllowCredentials() != null) {
            addHeader(
                    HEADER_ACCESS_CONTROL_ALLOW_CREDENTIALS,
                    response.getAccessControlAllowCredentials().toString(),
                    headers);
        }

        if (response.getAccessControlAllowHeaders() != null) {
            addHeader(
                    HEADER_ACCESS_CONTROL_ALLOW_HEADERS,
                    StringWriter.write(response.getAccessControlAllowHeaders()),
                    headers);
        }
        if (response.getAccessControlAllowOrigin() != null) {
            addHeader(
                    HEADER_ACCESS_CONTROL_ALLOW_ORIGIN,
                    response.getAccessControlAllowOrigin(),
                    headers);
        }

        if (response.getAccessControlAllowMethods() != null) {
            addHeader(
                    HEADER_ACCESS_CONTROL_ALLOW_METHODS,
                    MethodWriter.write(response.getAccessControlAllowMethods()),
                    headers);
        }
        if (response.getAccessControlExposeHeaders() != null) {
            addHeader(
                    HeaderConstants.HEADER_ACCESS_CONTROL_EXPOSE_HEADERS,
                    StringWriter.write(response.getAccessControlExposeHeaders()),
                    headers);
        }
        if (response.getAccessControlMaxAge() > 0) {
            addHeader(
                    HeaderConstants.HEADER_ACCESS_CONTROL_MAX_AGE,
                    Integer.toString(response.getAccessControlMaxAge()),
                    headers);
        }
    }

    /**
     * Remove the headers that are mapped to the framework's API from the given message's list of
     * headers.
     *
     * @param message The message to update.
     */
    public static void keepExtensionHeadersOnly(Message message) {
        Series<Header> headers = message.getHeaders();
        Series<Header> extensionHeaders = new Series<>(Header.class);
        for (Header header : headers) {
            if (!STANDARD_HEADERS.contains(header.getName())) {
                extensionHeaders.add(header);
            }
        }
        message.getAttributes().put(HeaderConstants.ATTRIBUTE_HEADERS, extensionHeaders);
    }

    /**
     * Copies extension headers into a request or a response.
     *
     * @param headers The headers to copy.
     * @param message The message to update.
     */
    public static void copyExtensionHeaders(Series<Header> headers, Message message) {
        if (headers != null) {
            Series<Header> extensionHeaders = message.getHeaders();
            for (Header header : headers) {
                if (!STANDARD_HEADERS.contains(header.getName())) {
                    extensionHeaders.add(header);
                }
            }
        }
    }

    /**
     * Copies headers into a response.
     *
     * @param headers The headers to copy.
     * @param response The response to modify.
     */
    public static void copyResponseTransportHeaders(Series<Header> headers, Response response) {
        if (headers == null) {
            return;
        }
        for (Header header : headers) {
            HeaderHandler handler = RESPONSE_HEADER_HANDLERS.get(header.getName().toLowerCase());
            if (handler != null) {
                handler.handle(header, response, headers);
            }
        }
    }

    /**
     * Extracts entity headers and updates a given representation or create an empty one when at
     * least one entity header is present.
     *
     * @param headers The headers to copy.
     * @param representation The representation to update or null.
     * @return a representation updated with the given entity headers.
     * @see HeaderUtils#copyResponseTransportHeaders(Series, Response)
     */
    public static Representation extractEntityHeaders(
            Iterable<Header> headers, Representation representation) {
        Representation result = representation == null ? new EmptyRepresentation() : representation;
        boolean entityHeaderFound = false;

        if (headers != null) {
            for (Header header : headers) {
                RepresentationHeaderHandler handler =
                        REPRESENTATION_HEADER_HANDLERS.get(header.getName().toLowerCase());
                if (handler != null) {
                    handler.handle(header, result);
                    entityHeaderFound = true;
                }
            }
        }

        // If no representation was initially expected and no entity header
        // is found, then do not return any representation
        if ((representation == null) && !entityHeaderFound) {
            result = null;
        }

        return result;
    }

    /**
     * Returns the content length of the request entity if known, {@link
     * Representation#UNKNOWN_SIZE} otherwise.
     *
     * @return The request content length.
     */
    public static long getContentLength(Series<Header> headers) {
        long contentLength = UNKNOWN_SIZE;

        if (headers != null) {
            // Extract the content length header
            for (Header header : headers) {
                if (HEADER_CONTENT_LENGTH.equalsIgnoreCase(header.getName())) {
                    try {
                        contentLength = Long.parseLong(header.getValue());
                    } catch (NumberFormatException e) {
                        contentLength = UNKNOWN_SIZE;
                    }
                }
            }
        }

        return contentLength;
    }

    /**
     * Indicates if the given character is alphabetical (a-z or A-Z).
     *
     * @param character The character to test.
     * @return True if the given character is alphabetical (a-z or A-Z).
     */
    public static boolean isAlpha(int character) {
        return isUpperCase(character) || isLowerCase(character);
    }

    /**
     * Indicates if the given character is in the ASCII range.
     *
     * @param character The character to test.
     * @return True if the given character is in the ASCII range.
     */
    public static boolean isAsciiChar(int character) {
        return (character >= 0) && (character <= 127);
    }

    /**
     * Indicates if the given character is a carriage return.
     *
     * @param character The character to test.
     * @return True if the given character is a carriage return.
     */
    public static boolean isCarriageReturn(int character) {
        return (character == 13);
    }

    /**
     * Indicates if the entity is chunked.
     *
     * @return True if the entity is chunked.
     */
    public static boolean isChunkedEncoding(Series<Header> headers) {
        boolean result = false;

        if (headers != null) {
            final String header =
                    headers.getFirstValue(HeaderConstants.HEADER_TRANSFER_ENCODING, true);
            result = "chunked".equalsIgnoreCase(header);
        }

        return result;
    }

    /**
     * Indicates if the given character is a comma, the character used as header value separator.
     *
     * @param character The character to test.
     * @return True if the given character is a comma.
     */
    public static boolean isComma(int character) {
        return (character == ',');
    }

    /**
     * Indicates if the given character is a comment text. It means {@link #isText(int)} returns
     * true and the character is not '(' or ')'.
     *
     * @param character The character to test.
     * @return True if the given character is a quoted text.
     */
    public static boolean isCommentText(int character) {
        return isText(character) && (character != '(') && (character != ')');
    }

    /**
     * Indicates if the connection must be closed.
     *
     * @param headers The headers to test.
     * @return True if the connection must be closed.
     */
    public static boolean isConnectionClose(Series<Header> headers) {
        boolean result = false;

        if (headers != null) {
            String header = headers.getFirstValue(HeaderConstants.HEADER_CONNECTION, true);
            result = "close".equalsIgnoreCase(header);
        }

        return result;
    }

    /**
     * Indicates if the given character is a control character.
     *
     * @param character The character to test.
     * @return True if the given character is a control character.
     */
    public static boolean isControlChar(int character) {
        return ((character >= 0) && (character <= 31)) || (character == 127);
    }

    /**
     * Indicates if the given character is a digit (0-9).
     *
     * @param character The character to test.
     * @return True if the given character is a digit (0-9).
     */
    public static boolean isDigit(int character) {
        return (character >= '0') && (character <= '9');
    }

    /**
     * Indicates if the given character is a double quote.
     *
     * @param character The character to test.
     * @return True if the given character is a double quote.
     */
    public static boolean isDoubleQuote(int character) {
        return (character == 34);
    }

    /**
     * Indicates if the given character is a horizontal tab.
     *
     * @param character The character to test.
     * @return True if the given character is a horizontal tab.
     */
    public static boolean isHorizontalTab(int character) {
        return (character == 9);
    }

    /**
     * Indicates if the given character is in ISO Latin 1 (8859-1) range. Note that this range is a
     * superset of ASCII and a subrange of Unicode (UTF-8).
     *
     * @param character The character to test.
     * @return True if the given character is in ISO Latin 1 range.
     */
    public static boolean isLatin1Char(int character) {
        return (character >= 0) && (character <= 255);
    }

    /**
     * Indicates if the given character is a value separator.
     *
     * @param character The character to test.
     * @return True if the given character is a value separator.
     */
    public static boolean isLinearWhiteSpace(int character) {
        return (isCarriageReturn(character)
                || isSpace(character)
                || isLineFeed(character)
                || HeaderUtils.isHorizontalTab(character));
    }

    /**
     * Indicates if the given character is a line feed.
     *
     * @param character The character to test.
     * @return True if the given character is a line feed.
     */
    public static boolean isLineFeed(int character) {
        return (character == 10);
    }

    /**
     * Indicates if the given character is lower case (a-z).
     *
     * @param character The character to test.
     * @return True if the given character is lower case (a-z).
     */
    public static boolean isLowerCase(int character) {
        return (character >= 'a') && (character <= 'z');
    }

    /**
     * Indicates if the given character marks the start of a quoted pair.
     *
     * @param character The character to test.
     * @return True if the given character marks the start of a quoted pair.
     */
    public static boolean isQuoteCharacter(int character) {
        return (character == '\\');
    }

    /**
     * Indicates if the given character is a quoted text. It means {@link #isText(int)} returns true
     * and {@link #isDoubleQuote(int)} returns false.
     *
     * @param character The character to test.
     * @return True if the given character is a quoted text.
     */
    public static boolean isQuotedText(int character) {
        return isText(character) && !isDoubleQuote(character);
    }

    /**
     * Indicates if the given character is a semicolon, the character used as a header parameter
     * separator.
     *
     * @param character The character to test.
     * @return True if the given character is a semicolon.
     */
    public static boolean isSemiColon(int character) {
        return (character == ';');
    }

    /**
     * Indicates if the given character is a separator.
     *
     * @param character The character to test.
     * @return True if the given character is a separator.
     */
    public static boolean isSeparator(int character) {
        return switch (character) {
            case '(',
                    ')',
                    '<',
                    '>',
                    '@',
                    ',',
                    ';',
                    ':',
                    '\\',
                    '"',
                    '/',
                    '[',
                    ']',
                    '?',
                    '=',
                    '{',
                    '}',
                    ' ',
                    '\t' ->
                    true;
            default -> false;
        };
    }

    /**
     * Indicates if the given character is a space.
     *
     * @param character The character to test.
     * @return True if the given character is a space.
     */
    public static boolean isSpace(int character) {
        return (character == 32);
    }

    /**
     * Indicates if the given character is textual (ISO Latin 1 and not a control character).
     *
     * @param character The character to test.
     * @return True if the given character is textual.
     */
    public static boolean isText(int character) {
        return isLatin1Char(character) && !isControlChar(character);
    }

    /**
     * Indicates if the token is valid.<br>
     * Only contains valid token characters.
     *
     * @param token The token to check
     * @return True if the token is valid.
     */
    public static boolean isToken(CharSequence token) {
        for (int i = 0; i < token.length(); i++) {
            if (!isTokenChar(token.charAt(i))) {
                return false;
            }
        }

        return true;
    }

    /**
     * Indicates if the given character is a token character (text and not a separator).
     *
     * @param character The character to test.
     * @return True if the given character is a token character (text and not a separator).
     */
    public static boolean isTokenChar(int character) {
        return isAsciiChar(character) && !isSeparator(character);
    }

    /**
     * Indicates if the given character is upper case (A-Z).
     *
     * @param character The character to test.
     * @return True if the given character is upper case (A-Z).
     */
    public static boolean isUpperCase(int character) {
        return (character >= 'A') && (character <= 'Z');
    }

    /**
     * Writes a new line.
     *
     * @param os The output stream.
     * @throws IOException
     */
    public static void writeCRLF(OutputStream os) throws IOException {
        os.write(13); // CR
        os.write(10); // LF
    }

    /**
     * Writes a header line.
     *
     * @param header The header to write.
     * @param os The output stream.
     * @throws IOException
     */
    public static void writeHeaderLine(Header header, OutputStream os) throws IOException {
        os.write(StringUtils.getAsciiBytes(header.getName()));
        os.write(':');
        os.write(' ');

        if (header.getValue() != null) {
            os.write(StringUtils.getLatin1Bytes(header.getValue()));
        }

        os.write(13); // CR
        os.write(10); // LF
    }

    // Functional interface for handlers that need access to both header and response
    @FunctionalInterface
    private interface HeaderHandler {
        void handle(Header header, Response response, Series<Header> allHeaders);
    }

    // Functional interface for handlers that need access to both header and representation
    @FunctionalInterface
    private interface RepresentationHeaderHandler {
        void handle(Header header, Representation representation);
    }

    /**
     * Private constructor to ensure that the class acts as a true utility class i.e., it isn't
     * instantiable and extensible.
     */
    private HeaderUtils() {}
}
