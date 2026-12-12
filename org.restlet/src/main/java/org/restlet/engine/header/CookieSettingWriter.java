/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.header;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.data.CookieSetting;
import org.restlet.data.SameSite;
import org.restlet.engine.util.DateUtils;

/**
 * Cookie setting header writer.
 *
 * @author Jerome Louvel
 */
public class CookieSettingWriter extends HeaderWriter<CookieSetting> {

    /**
     * Writes a cookie setting.
     *
     * @param cookieSetting The cookie setting to format.
     * @return The formatted cookie setting.
     */
    public static String write(CookieSetting cookieSetting) {
        return new CookieSettingWriter().append(cookieSetting).toString();
    }

    /**
     * Writes a list of cookie settings.
     *
     * @param cookieSettings The cookie settings to write.
     * @return The formatted cookie setting.
     */
    public static String write(List<CookieSetting> cookieSettings) {
        return new CookieSettingWriter().append(cookieSettings).toString();
    }

    @Override
    public CookieSettingWriter append(CookieSetting cookieSetting) throws IllegalArgumentException {
        String name = cookieSetting.getName();
        String value = cookieSetting.getValue();

        if ((name == null) || (name.isEmpty())) {
            throw new IllegalArgumentException("Can't write cookie. Invalid name detected");
        }

        append(name).append('=');

        if ((value != null) && (!value.isEmpty())) {
            append(value);
        }

        // RFC 6265 section 5.2.3 and 5.2.4: attribute values are never quoted
        String path = cookieSetting.getPath();

        if ((path != null) && (!path.isEmpty())) {
            append("; Path=").append(path);
        }

        // Max-Age is preferred by recent user agents, Expires is still needed by old ones
        int maxAge = cookieSetting.getMaxAge();

        if (maxAge >= 0) {
            Date expires = new Date(System.currentTimeMillis() + (maxAge * 1000L));
            append("; Expires=")
                    .append(DateUtils.format(expires, DateUtils.FORMAT_RFC_1123.getFirst()));
            append("; Max-Age=").append(Integer.toString(maxAge));
        }

        String domain = cookieSetting.getDomain();

        if ((domain != null) && (!domain.isEmpty())) {
            append("; Domain=").append(domain.toLowerCase());
        }

        if (cookieSetting.isSecure()) {
            append("; Secure");
        }

        if (cookieSetting.isAccessRestricted()) {
            append("; HttpOnly");
        }

        SameSite sameSite = cookieSetting.getSameSite();

        if (sameSite != null) {
            append("; SameSite=").append(sameSite.getHeaderValue());
        }

        if (cookieSetting.isPartitioned()) {
            append("; Partitioned");
        }

        for (String problem : problems(cookieSetting)) {
            Context.getCurrentLogger()
                    .log(
                            Level.WARNING,
                            "The cookie \"{0}\" is written as is but browsers ignore it: {1}.",
                            new Object[] {cookieSetting.getName(), problem});
        }

        return this;
    }

    /**
     * Lists the rules of browsers that a cookie setting breaks, which make them ignore the cookie.
     * The cookie is written as is anyway, so that a proxy relays what a backend sent.
     *
     * @param cookieSetting The cookie setting to check.
     * @return The broken rules, empty if none.
     * @see <a href="https://datatracker.ietf.org/doc/html/draft-ietf-httpbis-rfc6265bis">RFC
     *     6265bis, section 4.1.3 for the name prefixes</a>
     */
    static List<String> problems(CookieSetting cookieSetting) {
        List<String> result = new ArrayList<>();
        boolean secure = cookieSetting.isSecure();
        String name = cookieSetting.getName() == null ? "" : cookieSetting.getName();

        if (cookieSetting.isPartitioned() && !secure) {
            result.add("a Partitioned cookie needs the Secure attribute");
        }

        if (cookieSetting.getSameSite() == SameSite.NONE && !secure) {
            result.add("a SameSite=None cookie needs the Secure attribute");
        }

        addPrefixProblems(cookieSetting, name, result);

        return result;
    }

    /** Adds the broken rules of the __Secure- and __Host- name prefixes. */
    private static void addPrefixProblems(
            CookieSetting cookieSetting, String name, List<String> result) {
        boolean secure = cookieSetting.isSecure();

        // Browsers match the prefixes ignoring the case (RFC 6265bis, section 5.4)
        if (name.regionMatches(true, 0, "__Secure-", 0, 9)) {
            if (!secure) {
                result.add("the __Secure- prefix needs the Secure attribute");
            }
        } else if (name.regionMatches(true, 0, "__Host-", 0, 7)) {
            if (!secure) {
                result.add("the __Host- prefix needs the Secure attribute");
            }

            if (!"/".equals(cookieSetting.getPath())) {
                result.add("the __Host- prefix needs a Path of /");
            }

            String domain = cookieSetting.getDomain();

            if (domain != null && !domain.isEmpty()) {
                result.add("the __Host- prefix forbids the Domain attribute");
            }
        }
    }
}
