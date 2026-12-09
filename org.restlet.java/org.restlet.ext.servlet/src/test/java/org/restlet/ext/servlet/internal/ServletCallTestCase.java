/**
 * Copyright 2005-2024 Qlik
 * 
 * The contents of this file is subject to the terms of the Apache 2.0 open
 * source license available at http://www.opensource.org/licenses/apache-2.0
 * 
 * Restlet is a registered trademark of QlikTech International AB.
 */

package org.restlet.ext.servlet.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.representation.Representation;

/**
 * Tests that {@link ServletCall} reads the request entity from the body, as the
 * other server connectors do, form posts included (#1817).
 */
public class ServletCallTestCase {

    /**
     * Returns a servlet request with the given headers and body. Asking it for
     * its parameters fails the test, as the container would then parse the
     * form with its own charset and size limit, and mix in the query string.
     */
    private static HttpServletRequest request(Map<String, String> headers,
            String queryString, byte[] body) {
        ByteArrayInputStream in = new ByteArrayInputStream(body);
        ServletInputStream stream = new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return in.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public int read() {
                return in.read();
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                throw new UnsupportedOperationException();
            }
        };

        return (HttpServletRequest) Proxy.newProxyInstance(
                ServletCallTestCase.class.getClassLoader(),
                new Class<?>[] { HttpServletRequest.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                    case "getHeaderNames":
                        return Collections.enumeration(headers.keySet());
                    case "getHeaders":
                        return Collections.enumeration(Collections
                                .singletonList(headers.get(args[0])));
                    case "getHeader":
                        return headers.get(args[0]);
                    case "getContentType":
                        return headers.get("Content-Type");
                    case "getQueryString":
                        return queryString;
                    case "getInputStream":
                        return stream;
                    case "getParameter":
                    case "getParameterMap":
                    case "getParameterNames":
                    case "getParameterValues":
                        throw new AssertionError(
                                "The container must not parse the form");
                    default:
                        throw new UnsupportedOperationException(
                                method.getName());
                    }
                });
    }

    @Test
    public void readsAFormPostFromTheBody() throws IOException {
        byte[] body = "name=J%C3%A9r%C3%B4me&size=big"
                .getBytes(StandardCharsets.US_ASCII);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/x-www-form-urlencoded");
        headers.put("Content-Length", String.valueOf(body.length));

        ServletCall call = new ServletCall("localhost", 8080,
                request(headers, "size=small", body), null);
        Representation entity = call.getRequestEntity();

        assertNotNull(entity);
        assertEquals(MediaType.APPLICATION_WWW_FORM, entity.getMediaType());
        Form form = new Form(entity);
        assertEquals(2, form.size());
        assertEquals("Jérôme", form.getFirstValue("name"));
        assertEquals("big", form.getFirstValue("size"));
    }
}
