/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.header;

/**
 * Constants related to the HTTP protocol.
 *
 * @author Jerome Louvel
 */
public final class HeaderConstants {
    private HeaderConstants() {
        /* This utility class should not be instantiated */
    }

    // --------------------
    // --- Expectations ---
    // --------------------

    public static final String EXPECT_CONTINUE = "100-continue";

    // ------------------------
    // --- Cache directives ---
    // ------------------------

    public static final String CACHE_NO_CACHE = "no-cache";

    public static final String CACHE_NO_STORE = "no-store";

    public static final String CACHE_MAX_AGE = "max-age";

    public static final String CACHE_MAX_STALE = "max-stale";

    public static final String CACHE_MIN_FRESH = "min-fresh";

    public static final String CACHE_NO_TRANSFORM = "no-transform";

    public static final String CACHE_ONLY_IF_CACHED = "only-if-cached";

    public static final String CACHE_PUBLIC = "public";

    public static final String CACHE_PRIVATE = "private";

    public static final String CACHE_MUST_REVALIDATE = "must-revalidate";

    public static final String CACHE_PROXY_MUST_REVALIDATE = "proxy-revalidate";

    public static final String CACHE_SHARED_MAX_AGE = "s-maxage";

    public static final String CACHE_MUST_UNDERSTAND = "must-understand";

    public static final String CACHE_IMMUTABLE = "immutable";

    public static final String CACHE_STALE_WHILE_REVALIDATE = "stale-while-revalidate";

    public static final String CACHE_STALE_IF_ERROR = "stale-if-error";

    // ---------------------
    // --- Header names ---
    // ---------------------

    public static final String HEADER_ACCEPT = "Accept";

    public static final String HEADER_ACCEPT_CHARSET = "Accept-Charset";

    public static final String HEADER_ACCEPT_ENCODING = "Accept-Encoding";

    public static final String HEADER_ACCEPT_LANGUAGE = "Accept-Language";

    public static final String HEADER_ACCEPT_PATCH = "Accept-Patch";

    public static final String HEADER_ACCEPT_RANGES = "Accept-Ranges";

    public static final String HEADER_ACCESS_CONTROL_ALLOW_CREDENTIALS =
            "Access-Control-Allow-Credentials";

    public static final String HEADER_ACCESS_CONTROL_ALLOW_HEADERS = "Access-Control-Allow-Headers";

    public static final String HEADER_ACCESS_CONTROL_ALLOW_METHODS = "Access-Control-Allow-Methods";

    public static final String HEADER_ACCESS_CONTROL_ALLOW_ORIGIN = "Access-Control-Allow-Origin";

    public static final String HEADER_ACCESS_CONTROL_EXPOSE_HEADERS =
            "Access-Control-Expose-Headers";

    public static final String HEADER_ACCESS_CONTROL_MAX_AGE = "Access-Control-Max-Age";

    public static final String HEADER_ACCESS_CONTROL_REQUEST_HEADERS =
            "Access-Control-Request-Headers";

    public static final String HEADER_ACCESS_CONTROL_REQUEST_METHOD =
            "Access-Control-Request-Method";

    public static final String HEADER_AGE = "Age";

    public static final String HEADER_ALLOW = "Allow";

    public static final String HEADER_AUTHENTICATION_INFO = "Authentication-Info";

    public static final String HEADER_AUTHORIZATION = "Authorization";

    public static final String HEADER_CACHE_CONTROL = "Cache-Control";

    public static final String HEADER_CONNECTION = "Connection";

    public static final String HEADER_CONTENT_DISPOSITION = "Content-Disposition";

    public static final String HEADER_CONTENT_ENCODING = "Content-Encoding";

    public static final String HEADER_CONTENT_LANGUAGE = "Content-Language";

    public static final String HEADER_CONTENT_LENGTH = "Content-Length";

    public static final String HEADER_CONTENT_LOCATION = "Content-Location";

    public static final String HEADER_CONTENT_MD5 = "Content-MD5";

    public static final String HEADER_CONTENT_RANGE = "Content-Range";

    public static final String HEADER_CONTENT_TYPE = "Content-Type";

    public static final String HEADER_COOKIE = "Cookie";

    public static final String HEADER_DATE = "Date";

    public static final String HEADER_ETAG = "ETag";

    public static final String HEADER_EXPECT = "Expect";

    public static final String HEADER_EXPIRES = "Expires";

    public static final String HEADER_FROM = "From";

    public static final String HEADER_HOST = "Host";

    public static final String HEADER_IF_MATCH = "If-Match";

    public static final String HEADER_IF_MODIFIED_SINCE = "If-Modified-Since";

    public static final String HEADER_IF_NONE_MATCH = "If-None-Match";

    public static final String HEADER_IF_RANGE = "If-Range";

    public static final String HEADER_IF_UNMODIFIED_SINCE = "If-Unmodified-Since";

    public static final String HEADER_LAST_MODIFIED = "Last-Modified";

    public static final String HEADER_LOCATION = "Location";

    public static final String HEADER_MAX_FORWARDS = "Max-Forwards";

    public static final String HEADER_ORIGIN = "Origin";

    public static final String HEADER_PRAGMA = "Pragma";

    public static final String HEADER_PROXY_AUTHENTICATE = "Proxy-Authenticate";

    public static final String HEADER_PROXY_AUTHORIZATION = "Proxy-Authorization";

    public static final String HEADER_RANGE = "Range";

    public static final String HEADER_REFERRER = "Referer";

    public static final String HEADER_RETRY_AFTER = "Retry-After";

    public static final String HEADER_SERVER = "Server";

    public static final String HEADER_SET_COOKIE = "Set-Cookie";

    public static final String HEADER_SLUG = "Slug";

    public static final String HEADER_TRAILER = "Trailer";

    public static final String HEADER_TRANSFER_ENCODING = "Transfer-Encoding";

    public static final String HEADER_TRANSFER_EXTENSION = "TE";

    public static final String HEADER_UPGRADE = "Upgrade";

    public static final String HEADER_USER_AGENT = "User-Agent";

    public static final String HEADER_VARY = "Vary";

    public static final String HEADER_VIA = "Via";

    public static final String HEADER_WARNING = "Warning";

    public static final String HEADER_WWW_AUTHENTICATE = "WWW-Authenticate";

    public static final String HEADER_X_FORWARDED_FOR = "X-Forwarded-For";

    public static final String HEADER_X_FORWARDED_PORT = "X-Forwarded-Port";

    public static final String HEADER_X_FORWARDED_PROTO = "X-Forwarded-Proto";

    public static final String HEADER_X_HTTP_METHOD_OVERRIDE = "X-HTTP-Method-Override";

    // -------------------------
    // --- Attribute names ---
    // -------------------------

    public static final String ATTRIBUTE_HEADERS = "org.restlet.http.headers";

    public static final String ATTRIBUTE_VERSION = "org.restlet.http.version";

    /**
     * Response attribute holding a {@code Series<Header>} that server connectors supporting it
     * write as-is, each name replacing the values produced from the Restlet API. Headers defining
     * the message framing, such as Content-Type, Content-Length or Connection, are ignored. Unlike
     * {@link org.restlet.Message#getHeaders()}, it may carry standard headers, for protocols
     * relaying headers they don't interpret.
     */
    public static final String ATTRIBUTE_RAW_RESPONSE_HEADERS =
            "org.restlet.http.rawResponseHeaders";

    /**
     * Request attribute holding a {@code Series<Header>} that client connectors supporting it write
     * as-is, each name replacing the values produced from the Restlet API or the connector
     * configuration, such as its {@code userAgentField} parameter. A Host header is written as-is,
     * explicit default port included, while the connection still goes to the resource reference.
     * Headers defining the connection or the message length, such as Content-Length or Connection,
     * are ignored. Unlike {@link org.restlet.Message#getHeaders()}, it may carry standard headers,
     * for SDKs that serialize and sign their own requests.
     */
    public static final String ATTRIBUTE_RAW_REQUEST_HEADERS = "org.restlet.http.rawRequestHeaders";

    /**
     * Boolean request attribute. When true, client connectors supporting it return the response as
     * soon as its head is received, without first reading ahead to tell whether its body is empty:
     * the response entity may then be an empty stream rather than null. HTTP/2 and HTTP/3 responses
     * always behave this way; over HTTP/1.1, it lets callers time out on the response head alone
     * when a streaming peer delays its first body byte.
     */
    public static final String ATTRIBUTE_STREAMED_RESPONSE = "org.restlet.http.streamedResponse";

    /**
     * Response attribute holding the complete length (a {@code Long}, in bytes) of the entity for
     * which a range request was not satisfiable. The headers of a 416 (Range Not Satisfiable)
     * response then carry <code>Content-Range: bytes *&#47;length</code> (RFC 9110 section 14.4).
     */
    public static final String ATTRIBUTE_RANGE_COMPLETE_LENGTH =
            "org.restlet.http.range.completeLength";

    public static final String ATTRIBUTE_HTTPS_KEY_SIZE = "org.restlet.https.keySize";

    public static final String ATTRIBUTE_HTTPS_SSL_SESSION_ID = "org.restlet.https.sslSessionId";

    /**
     * Request attribute holding the host name (a {@code String}, in lower case) that the client
     * requested with the TLS "server name indication" extension (SNI), when it requested one,
     * whether or not the server maps a certificate to it. A server can compare it with the host of
     * the request (the "Host" header or the ":authority" pseudo-header) to refuse a request meant
     * for another host, for example with 421 (Misdirected Request).
     */
    public static final String ATTRIBUTE_HTTPS_SERVER_NAME = "org.restlet.https.serverName";
}
