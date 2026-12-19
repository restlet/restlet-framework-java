/**
 * Copyright 2005-2026 Qlik
 * <p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 * <p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.header;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.CacheDirective;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.CookieSetting;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import org.restlet.data.Status;
import org.restlet.util.Series;

/**
 * Unit test for the precedence of the headers set through {@code getHeaders()} over the ones of the
 * Java API (#1198).
 */
class HeaderUtilsRawHeadersTestCase {

    private static final String PROPERTY = "org.restlet.engine.header.rawHeadersPrecedence";

    @BeforeEach
    void enableRawHeadersPrecedence() {
        System.setProperty(PROPERTY, "true");
    }

    @AfterEach
    void restoreRawHeadersPrecedence() {
        System.clearProperty(PROPERTY);
    }

    @Test
    void rawStandardHeaders_byDefault_areStillIgnored() {
        System.clearProperty(PROPERTY);
        Request request = newRequest();
        request.getHeaders().add("Authorization", "Bearer abc");
        Response response = newResponse();
        response.getHeaders().add("Cache-Control", "max-age=60");

        Series<Header> sent = new Series<>(Header.class);
        HeaderUtils.addRequestHeaders(request, sent);
        Series<Header> answered = new Series<>(Header.class);
        HeaderUtils.addResponseHeaders(response, answered);

        assertEquals(List.of(), values(sent, "Authorization"));
        assertEquals(List.of(), values(answered, "Cache-Control"));
    }

    @Test
    void request_rawAuthorization_isWritten() {
        Request request = newRequest();
        request.getHeaders().add("Authorization", "Bearer abc");

        assertEquals(List.of("Bearer abc"), values(requestHeaders(request), "Authorization"));
    }

    @Test
    void request_rawAuthorization_replacesTheChallengeResponse() {
        Request request = newRequest();
        request.setChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "scott", "tiger"));
        request.getHeaders().add("Authorization", "Bearer abc");

        assertEquals(List.of("Bearer abc"), values(requestHeaders(request), "Authorization"));
    }

    @Test
    void request_rawHeaderName_isMatchedIgnoringCase() {
        Request request = newRequest();
        request.setChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "scott", "tiger"));
        request.getHeaders().add("authorization", "Bearer abc");

        assertEquals(List.of("Bearer abc"), values(requestHeaders(request), "Authorization"));
    }

    @Test
    void request_rawAccept_replacesTheAcceptedMediaTypes() {
        Request request = newRequest();
        request.getClientInfo().getAcceptedMediaTypes().add(new Preference<MediaType>(MediaType.TEXT_HTML));
        request.getHeaders().add("Accept", "application/json");

        assertEquals(List.of("application/json"), values(requestHeaders(request), "Accept"));
    }

    @Test
    void response_rawCacheControl_replacesTheCacheDirectives() {
        Response response = newResponse();
        response.getCacheDirectives().add(CacheDirective.noCache());
        response.getHeaders().add("Cache-Control", "max-age=60");

        assertEquals(List.of("max-age=60"), values(responseHeaders(response), "Cache-Control"));
    }

    @Test
    void response_rawCorsHeader_isWritten() {
        Response response = newResponse();
        response.getHeaders().add("Access-Control-Max-Age", "600");

        assertEquals(
                List.of("600"), values(responseHeaders(response), "Access-Control-Max-Age"));
    }

    @Test
    void response_severalRawSetCookie_areAllKeptAndReplaceTheCookieSettings() {
        Response response = newResponse();
        response.getCookieSettings().add(new CookieSetting("api", "1"));
        response.getHeaders().add("Set-Cookie", "raw1=1");
        response.getHeaders().add("Set-Cookie", "raw2=2");

        assertEquals(
                List.of("raw1=1", "raw2=2"), values(responseHeaders(response), "Set-Cookie"));
    }

    @Test
    void request_rawHostConnectionAndContentLength_areWritten() {
        Request request = newRequest();
        request.getHeaders().add("Host", "other.example.org");
        request.getHeaders().add("Connection", "close");
        request.getHeaders().add("Content-Length", "999");

        Series<Header> sent = requestHeaders(request);

        assertEquals(List.of("other.example.org"), values(sent, "Host"));
        assertEquals(List.of("close"), values(sent, "Connection"));
        assertEquals(List.of("999"), values(sent, "Content-Length"));
    }

    @Test
    void request_rawUserAgent_replacesTheDefaultOne() {
        Request request = newRequest();
        request.getHeaders().add("User-Agent", "sdk/1.0");

        assertEquals(List.of("sdk/1.0"), values(requestHeaders(request), "User-Agent"));
    }

    @Test
    void request_rawProxyAuthorization_replacesTheProxyChallengeResponse() {
        Request request = newRequest();
        request.setProxyChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "proxy", "secret"));
        request.getHeaders().add("Proxy-Authorization", "Bearer proxy-token");

        assertEquals(
                List.of("Bearer proxy-token"),
                values(requestHeaders(request), "Proxy-Authorization"));
    }

    @Test
    void response_rawAccessControlAllowOrigin_replacesTheApiValue() {
        Response response = newResponse();
        response.setAccessControlAllowOrigin("http://api.example.org");
        response.getHeaders().add("Access-Control-Allow-Origin", "http://raw.example.org");

        assertEquals(
                List.of("http://raw.example.org"),
                values(responseHeaders(response), "Access-Control-Allow-Origin"));
    }

    @Test
    void response_rawHeader_replacesAnEntityHeaderAlreadyInTheSeries() {
        Response response = newResponse();
        response.getHeaders().add("Content-Type", "application/x-custom");
        Series<Header> headers = new Series<>(Header.class);
        headers.add("Content-Type", "text/plain");

        HeaderUtils.addResponseHeaders(response, headers);

        assertEquals(List.of("application/x-custom"), values(headers, "Content-Type"));
    }

    @Test
    void request_extensionAndUnsupportedHeaders_areWrittenAsBefore() {
        Request request = newRequest();
        request.getHeaders().add("X-Custom", "1");
        request.getHeaders().add("Pragma", "no-cache");
        request.getHeaders().add("Transfer-Encoding", "chunked");

        Series<Header> sent = requestHeaders(request);

        assertEquals(List.of("1"), values(sent, "X-Custom"));
        assertEquals(List.of("no-cache"), values(sent, "Pragma"));
        assertEquals(List.of("chunked"), values(sent, "Transfer-Encoding"));
    }

    private static Request newRequest() {
        return new Request(Method.GET, "http://example.org/x");
    }

    private static Response newResponse() {
        Response response = new Response(newRequest());
        response.setStatus(Status.SUCCESS_OK);
        return response;
    }

    private static Series<Header> requestHeaders(Request request) {
        Series<Header> headers = new Series<>(Header.class);
        HeaderUtils.addGeneralHeaders(request, headers);
        HeaderUtils.addRequestHeaders(request, headers);
        return headers;
    }

    private static Series<Header> responseHeaders(Response response) {
        Series<Header> headers = new Series<>(Header.class);
        HeaderUtils.addGeneralHeaders(response, headers);
        HeaderUtils.addResponseHeaders(response, headers);
        return headers;
    }

    /** The values of the headers of a name, compared ignoring case, in order. */
    private static List<String> values(Series<Header> headers, String name) {
        List<String> result = new ArrayList<>();
        for (Header header : headers) {
            if (header.getName().equalsIgnoreCase(name)) {
                result.add(header.getValue());
            }
        }
        return result;
    }
}
