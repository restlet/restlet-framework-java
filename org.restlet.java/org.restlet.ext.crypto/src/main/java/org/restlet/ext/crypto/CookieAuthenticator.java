/**
 * Copyright 2005-2024 Qlik
 * 
 * The contents of this file is subject to the terms of the Apache 2.0 open
 * source license available at http://www.opensource.org/licenses/apache-2.0
 * 
 * Restlet is a registered trademark of QlikTech International AB.
 */

package org.restlet.ext.crypto;

import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.logging.Level;

import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.Cookie;
import org.restlet.data.CookieSetting;
import org.restlet.data.Form;
import org.restlet.data.Method;
import org.restlet.data.Parameter;
import org.restlet.data.Reference;
import org.restlet.ext.crypto.internal.CryptoUtils;
import org.restlet.security.ChallengeAuthenticator;

/**
 * Challenge authenticator based on browser cookies. This is useful when the web
 * application requires a finer grained control on the login and logout process
 * and can't rely solely on standard schemes such as
 * {@link ChallengeScheme#HTTP_BASIC}.<br>
 * <br>
 * Login can be automatically handled by intercepting HTTP POST calls to the
 * {@link #getLoginPath()} URI. The request entity should contain an HTML form
 * with two fields, the first one named {@link #getIdentifierFormName()} and the
 * second one named {@link #getSecretFormName()}.<br>
 * <br>
 * Logout can be automatically handled as well by intercepting HTTP GET or POST
 * calls to the {@link #getLogoutPath()} URI.<br>
 * <br>
 * After login or logout, the user's browser can be redirected to the URI
 * provided in a query parameter named by {@link #getRedirectQueryName()}.<br>
 * <br>
 * When the credentials are missing or stale, the
 * {@link #challenge(Response, boolean)} method is invoked by the parent class,
 * and its default behavior is to redirect the user's browser to the
 * {@link #getLoginFormPath()} URI, adding the URI of the target resource as a
 * query parameter of name {@link #getRedirectQueryName()}.<br>
 * <br>
 * Note that credentials, both identifier and secret, are stored in a cookie in
 * an encrypted manner. The default encryption algorithm is "AES", which doesn't
 * detect an altered cookie. Select "AES/GCM/NoPadding" with {@link
 * #setEncryptAlgorithm(String)} to do so: the secret key must then have at
 * least 16 bytes, and all the servers sharing the cookie must support it. It is
 * also strongly recommended to serve the application over HTTPS, as the cookie
 * is otherwise exposed to eavesdroppers, and to keep the secret key private.
 * <br>
 * <br>
 * By default, the redirection targets are taken from the request without any check, see {@link
 * #attemptRedirect(Request, Response)}.<br>
 * <br>
 * The credentials cookie is HttpOnly. It is not Secure, which is recommended
 * when the application is served over HTTPS: {@link
 * #getCredentialsCookie(Request, Response)} shows how to add it.
 *
 * @author Remi Dewitte
 * @author Jerome Louvel
 */
public class CookieAuthenticator extends ChallengeAuthenticator {

    /** The name of the cookie that stores log info. */
    private volatile String cookieName;

    /** The name of the algorithm used to encrypt the log info cookie value. */
    private volatile String encryptAlgorithm;

    /**
     * The secret key for the algorithm used to encrypt the log info cookie
     * value.
     */
    private volatile byte[] encryptSecretKey;

    /** The name of the HTML login form field containing the identifier. */
    private volatile String identifierFormName;

    /** Indicates if the login requests should be intercepted. */
    private volatile boolean interceptingLogin;

    /** Indicates if the logout requests should be intercepted. */
    private volatile boolean interceptingLogout;

    /** The URI path of the HTML login form to use to challenge the user. */
    private volatile String loginFormPath;

    /** The login URI path to intercept. */
    private volatile String loginPath;

    /** The logout URI path to intercept. */
    private volatile String logoutPath;

    /** Indicates if the server checks the age of the credentials cookie. */
    private volatile boolean cookieAgeChecked;

    /** The maximum age of the log info cookie. */
    private volatile int maxCookieAge;

    /**
     * The name of the query parameter containing the URI to redirect the
     * browser to after login or logout.
     */
    private volatile String redirectQueryName;

    /** The name of the HTML login form field containing the secret. */
    private volatile String secretFormName;

    /**
     * Constructor. Use the {@link ChallengeScheme#HTTP_COOKIE} pseudo-scheme.
     * 
     * @param context
     *            The parent context.
     * @param optional
     *            Indicates if this authenticator is optional so alternative
     *            authenticators down the chain can be attempted.
     * @param realm
     *            The name of the security realm.
     * @param encryptSecretKey
     *            The secret key used to encrypt the cookie value.
     */
    public CookieAuthenticator(Context context, boolean optional, String realm,
            byte[] encryptSecretKey) {
        super(context, optional, ChallengeScheme.HTTP_COOKIE, realm);
        this.cookieName = "Credentials";
        this.interceptingLogin = true;
        this.interceptingLogout = true;
        this.identifierFormName = "login";
        this.loginPath = "/login";
        this.logoutPath = "/logout";
        this.secretFormName = "password";
        this.encryptAlgorithm = "AES";
        this.encryptSecretKey = encryptSecretKey;
        this.maxCookieAge = -1;
        this.cookieAgeChecked = false;
        this.redirectQueryName = "targetUri";
    }

    /**
     * Constructor for mandatory cookie authenticators.
     * 
     * @param context
     *            The parent context.
     * @param realm
     *            The name of the security realm.
     * @param encryptSecretKey
     *            The secret key used to encrypt the cookie value.
     */
    public CookieAuthenticator(Context context, String realm,
            byte[] encryptSecretKey) {
        this(context, false, realm, encryptSecretKey);
    }

    /**
     * Attempts to redirect the user's browser to the URI provided in a query
     * parameter named by {@link #getRedirectQueryName()}.
     * <br>
     * <br>
     * The target is taken from the query without any check: a link can send the user to another
     * site (open redirect, CWE-601). {@link #challenge(Response, boolean)} follows the same query
     * parameter when {@link #getLoginFormPath()} is set, even before any login. An application
     * exposed to such links should override both methods, for example to choose the targets itself:
     *
     * <pre>
     * &#64;Override
     * protected void attemptRedirect(Request request, Response response) {
     *     response.redirectSeeOther("/home");
     * }
     *
     * // Only if a login form path is set
     * &#64;Override
     * public void challenge(Response response, boolean stale) {
     *     response.redirectSeeOther(getLoginFormPath());
     * }
     * </pre>
     *
     * @param request
     *            The current request.
     * @param response
     *            The current response.
     */
    protected void attemptRedirect(Request request, Response response) {
        String targetUri = request.getResourceRef().getQueryAsForm()
                .getFirstValue(getRedirectQueryName());

        if (targetUri != null) {
            response.redirectSeeOther(Reference.decode(targetUri));
        }
    }

    /**
     * Restores credentials from the cookie named {@link #getCookieName()} if
     * available. The usual processing is the followed.
     */
    @Override
    protected boolean authenticate(Request request, Response response) {
        // Restore credentials from the cookie, except on a login request: the ones of the form win
        Cookie credentialsCookie = request.getCookies().getFirst(getCookieName());

        if (credentialsCookie != null && !isLoggingIn(request, response)) {
            ChallengeResponse credentials = parseCredentials(credentialsCookie.getValue());

            // An unreadable or expired cookie doesn't erase the credentials of the request
            if (credentials != null) {
                if (isExpired(credentials)) {
                    getLogger().log(Level.FINE, "Ignoring the credentials cookie: it is too old");
                } else {
                    request.setChallengeResponse(credentials);
                }
            }
        }

        return super.authenticate(request, response);
    }

    /**
     * Indicates if the credentials come from a cookie issued longer ago than
     * the maximum age of the cookie. The time of issue is unknown (not
     * positive) when parseCredentials() doesn't set it.
     */
    private boolean isExpired(ChallengeResponse credentials) {
        long maxAge = getMaxCookieAge() * 1000L;
        long timeIssued = credentials.getTimeIssued();

        return isCookieAgeChecked() && maxAge > 0 && timeIssued > 0
                && System.currentTimeMillis() - timeIssued > maxAge;
    }

    /**
     * Sets or updates the credentials cookie.
     */
    @Override
    protected int authenticated(Request request, Response response) {
        try {
            CookieSetting credentialsCookie = getCredentialsCookie(request,
                    response);
            credentialsCookie.setValue(formatCredentials(request
                    .getChallengeResponse()));
            credentialsCookie.setMaxAge(getMaxCookieAge());
        } catch (GeneralSecurityException e) {
            getLogger().log(Level.SEVERE,
                    "Could not format credentials cookie", e);
        }

        return super.authenticated(request, response);
    }

    /**
     * Optionally handles the login and logout actions by intercepting the HTTP
     * calls to the {@link #getLoginPath()} and {@link #getLogoutPath()} URIs.
     */
    @Override
    protected int beforeHandle(Request request, Response response) {
        if (isLoggingIn(request, response)) {
            login(request, response);
        } else if (isLoggingOut(request, response)) {
            return logout(request, response);
        }

        return super.beforeHandle(request, response);
    }

    /**
     * This method should be overridden to return a login form representation.<br>
     * By default, it redirects the user's browser to the
     * {@link #getLoginFormPath()} URI, adding the URI of the target resource as
     * a query parameter of name {@link #getRedirectQueryName()}.<br>
     * In case the getLoginFormPath() is not set, it calls the parent's method.
     * <br>
     * The query parameter is followed without any check, see {@link #attemptRedirect(Request,
     * Response)}.
     */
    @Override
    public void challenge(Response response, boolean stale) {
        if (getLoginFormPath() == null) {
            super.challenge(response, stale);
        } else {
            Reference ref = response.getRequest().getResourceRef();
            String redirectQueryName = getRedirectQueryName();
            String redirectQueryValue = ref.getQueryAsForm().getFirstValue(
                    redirectQueryName, "");

            if ("".equals(redirectQueryValue)) {
                redirectQueryValue = new Reference(getLoginFormPath())
                        .addQueryParameter(redirectQueryName, ref.toString())
                        .toString();
            }

            response.redirectSeeOther(redirectQueryValue);
        }
    }

    /**
     * Formats the raws credentials to store in the cookie.
     * 
     * @param challenge
     *            The challenge response to format.
     * @return The raw credentials.
     * @throws GeneralSecurityException
     */
    public String formatCredentials(ChallengeResponse challenge)
            throws GeneralSecurityException {
        // Data buffer
        StringBuffer sb = new StringBuffer();

        // Indexes buffer
        StringBuffer isb = new StringBuffer();
        String timeIssued = Long.toString(System.currentTimeMillis());
        int i = timeIssued.length();
        sb.append(timeIssued);

        isb.append(i);

        String identifier = challenge.getIdentifier();
        sb.append('/');
        sb.append(identifier);

        i += identifier.length() + 1;
        isb.append(',').append(i);

        sb.append('/');
        sb.append(challenge.getSecret());

        // Store indexes at the end of the string
        sb.append('/');
        sb.append(isb);

        return Base64.getEncoder().encodeToString(CryptoUtils.encrypt(getEncryptAlgorithm(),
                getEncryptSecretKey(), sb.toString()));
    }

    /**
     * Returns the cookie name to use for the authentication credentials. By
     * default, it is is "Credentials".
     * 
     * @return The cookie name to use for the authentication credentials.
     */
    public String getCookieName() {
        return cookieName;
    }

    /**
     * Returns the credentials cookie setting. It first try to find an existing
     * cookie. If necessary, it creates a new one.
     *
     * <p>A new setting is HttpOnly, and not Secure. To add the Secure attribute
     * when the request is confidential, which is recommended with HTTPS,
     * override this method. Behind a proxy that ends the TLS connection the
     * request is not confidential: use setSecure(true) there.
     *
     * <pre>
     * &#64;Override
     * protected CookieSetting getCredentialsCookie(Request request, Response response) {
     *     CookieSetting cookie = super.getCredentialsCookie(request, response);
     *     cookie.setSecure(request.isConfidential());
     *     return cookie;
     * }
     * </pre>
     *
     * The same setting is used to delete the cookie at logout, so the
     * attributes set here apply to both.
     * 
     * @param request
     *            The current request.
     * @param response
     *            The current response.
     * @return The credentials cookie setting.
     */
    protected CookieSetting getCredentialsCookie(Request request,
            Response response) {
        CookieSetting credentialsCookie = response.getCookieSettings()
                .getFirst(getCookieName());

        if (credentialsCookie == null) {
            credentialsCookie = new CookieSetting(getCookieName(), null);
            credentialsCookie.setAccessRestricted(true);
            // authCookie.setVersion(1);

            if (request.getRootRef() != null) {
                String p = request.getRootRef().getPath();
                credentialsCookie.setPath(p == null ? "/" : p);
            } else {
                // authCookie.setPath("/");
            }

            response.getCookieSettings().add(credentialsCookie);
        }

        return credentialsCookie;
    }

    /**
     * Returns the name of the algorithm used to encrypt the log info cookie
     * value. By default, it returns "AES".
     * 
     * @return The name of the algorithm used to encrypt the log info cookie
     *         value.
     */
    public String getEncryptAlgorithm() {
        return encryptAlgorithm;
    }

    /**
     * Returns the secret key for the algorithm used to encrypt the log info
     * cookie value.
     * 
     * @return The secret key for the algorithm used to encrypt the log info
     *         cookie value.
     */
    public byte[] getEncryptSecretKey() {
        return encryptSecretKey;
    }

    /**
     * Returns the name of the HTML login form field containing the identifier.
     * Returns "login" by default.
     * 
     * @return The name of the HTML login form field containing the identifier.
     */
    public String getIdentifierFormName() {
        return identifierFormName;
    }

    /**
     * Returns the URI path of the HTML login form to use to challenge the user.
     * 
     * @return The URI path of the HTML login form to use to challenge the user.
     */
    public String getLoginFormPath() {
        return loginFormPath;
    }

    /**
     * Returns the login URI path to intercept.
     * 
     * @return The login URI path to intercept.
     */
    public String getLoginPath() {
        return loginPath;
    }

    /**
     * Returns the logout URI path to intercept.
     * 
     * @return The logout URI path to intercept.
     */
    public String getLogoutPath() {
        return logoutPath;
    }

    /**
     * Returns the maximum age of the log info cookie. By default, it uses -1 to
     * make the cookie only last until the end of the current browser session.
     *
     * <p>When it is greater than 0 and {@link #isCookieAgeChecked()} is true,
     * the server also ignores a credentials cookie issued longer ago than that:
     * as the cookie is issued again on each authenticated request, it is an
     * idle timeout, like the one of the browser. This is only reliable with the
     * "AES/GCM/NoPadding" encryption, see {@link #setEncryptAlgorithm(String)}.
     * 
     * @return The maximum age of the log info cookie.
     * @see CookieSetting#getMaxAge()
     */
    public int getMaxCookieAge() {
        return maxCookieAge;
    }

    /**
     * Returns the name of the query parameter containing the URI to redirect
     * the browser to after login or logout. By default, it uses "targetUri".
     * 
     * @return The name of the query parameter containing the URI to redirect
     *         the browser to after login or logout.
     */
    public String getRedirectQueryName() {
        return redirectQueryName;
    }

    /**
     * Returns the name of the HTML login form field containing the secret.
     * Returns "password" by default.
     * 
     * @return The name of the HTML login form field containing the secret.
     */
    public String getSecretFormName() {
        return secretFormName;
    }

    /**
     * Indicates if the server ignores a credentials cookie issued longer ago
     * than {@link #getMaxCookieAge()}. By default, it is false, to keep the
     * behavior of the former versions.
     *
     * @return True if the age of the cookie is checked.
     */
    public boolean isCookieAgeChecked() {
        return cookieAgeChecked;
    }

    /**
     * Indicates if the login requests should be intercepted.
     * 
     * @return True if the login requests should be intercepted.
     */
    public boolean isInterceptingLogin() {
        return interceptingLogin;
    }

    /**
     * Indicates if the logout requests should be intercepted.
     * 
     * @return True if the logout requests should be intercepted.
     */
    public boolean isInterceptingLogout() {
        return interceptingLogout;
    }

    /**
     * Indicates if the request is an attempt to log in and should be
     * intercepted.
     * 
     * @param request
     *            The current request.
     * @param response
     *            The current response.
     * @return True if the request is an attempt to log in and should be
     *         intercepted.
     */
    protected boolean isLoggingIn(Request request, Response response) {
        return isInterceptingLogin()
                && getLoginPath()
                        .equals(request.getResourceRef().getRemainingPart(
                                false, false))
                && Method.POST.equals(request.getMethod());
    }

    /**
     * Indicates if the request is an attempt to log out and should be
     * intercepted.
     * 
     * @param request
     *            The current request.
     * @param response
     *            The current response.
     * @return True if the request is an attempt to log out and should be
     *         intercepted.
     */
    protected boolean isLoggingOut(Request request, Response response) {
        return isInterceptingLogout()
                && getLogoutPath()
                        .equals(request.getResourceRef().getRemainingPart(
                                false, false))
                && (Method.GET.equals(request.getMethod()) || Method.POST
                        .equals(request.getMethod()));
    }

    /**
     * Processes the login request.
     * 
     * @param request
     *            The current request.
     * @param response
     *            The current response.
     */
    protected void login(Request request, Response response) {
        // Login detected
        Form form = new Form(request.getEntity());
        Parameter identifier = form.getFirst(getIdentifierFormName());
        Parameter secret = form.getFirst(getSecretFormName());

        // Set credentials
        ChallengeResponse cr = new ChallengeResponse(getScheme(),
                identifier != null ? identifier.getValue() : null,
                secret != null ? secret.getValue() : null);
        request.setChallengeResponse(cr);

        // Attempt to redirect
        attemptRedirect(request, response);
    }

    /**
     * Processes the logout request.
     * 
     * @param request
     *            The current request.
     * @param response
     *            The current response.
     */
    protected int logout(Request request, Response response) {
        // Clears the credentials
        request.setChallengeResponse(null);
        CookieSetting credentialsCookie = getCredentialsCookie(request,
                response);
        credentialsCookie.setMaxAge(0);

        // Attempt to redirect
        attemptRedirect(request, response);

        return STOP;
    }

    /**
     * Decodes the credentials stored in a cookie into a proper
     * {@link ChallengeResponse} object.
     * 
     * @param cookieValue
     *            The credentials to decode from cookie value.
     * @return The credentials as a proper challenge response.
     */
    protected ChallengeResponse parseCredentials(String cookieValue) {
        try {
            // 1) Decode Base64 string
            byte[] encrypted = Base64.getDecoder().decode(cookieValue);
            
            if (encrypted == null) {
                getLogger().warning(
                        "Cannot decode cookie credentials : " + cookieValue);
            }
            
            // 2) Decrypt the credentials
            String decrypted = CryptoUtils.decrypt(getEncryptAlgorithm(),
                    getEncryptSecretKey(), encrypted);

            // 3) Parse the decrypted cookie value
            int lastSlash = decrypted.lastIndexOf('/');
            String[] indexes = decrypted.substring(lastSlash + 1).split(",");
            int identifierIndex = Integer.parseInt(indexes[0]);
            int secretIndex = Integer.parseInt(indexes[1]);

            // 4) Create the challenge response
            ChallengeResponse cr = new ChallengeResponse(getScheme());
            cr.setRawValue(cookieValue);
            cr.setTimeIssued(Long.parseLong(decrypted.substring(0,
                    identifierIndex)));
            cr.setIdentifier(decrypted.substring(identifierIndex + 1,
                    secretIndex));
            cr.setSecret(decrypted.substring(secretIndex + 1, lastSlash));
            return cr;
        } catch (Exception e) {
            // Not an error of the application: any client may send such a value
            getLogger()
                    .log(
                            Level.FINE,
                            "Unable to decrypt cookie credentials: {0}",
                            e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Sets if the server ignores a credentials cookie issued longer ago than
     * {@link #getMaxCookieAge()}. It is only reliable with the
     * "AES/GCM/NoPadding" encryption, see {@link #setEncryptAlgorithm(String)}.
     *
     * @param cookieAgeChecked
     *            True if the age of the cookie must be checked.
     */
    public void setCookieAgeChecked(boolean cookieAgeChecked) {
        this.cookieAgeChecked = cookieAgeChecked;
    }

    /**
     * Sets the cookie name to use for the authentication credentials.
     * 
     * @param cookieName
     *            The cookie name to use for the authentication credentials.
     */
    public void setCookieName(String cookieName) {
        this.cookieName = cookieName;
    }

    /**
     * Sets the name of the algorithm used to encrypt the log info cookie value.
     * 
     * @param secretAlgorithm
     *            The name of the algorithm used to encrypt the log info cookie
     *            value.
     */
    public void setEncryptAlgorithm(String secretAlgorithm) {
        this.encryptAlgorithm = secretAlgorithm;
    }

    /**
     * Sets the secret key for the algorithm used to encrypt the log info cookie
     * value.
     * 
     * @param secretKey
     *            The secret key for the algorithm used to encrypt the log info
     *            cookie value.
     */
    public void setEncryptSecretKey(byte[] secretKey) {
        this.encryptSecretKey = secretKey;
    }

    /**
     * Sets the name of the HTML login form field containing the identifier.
     * 
     * @param loginInputName
     *            The name of the HTML login form field containing the
     *            identifier.
     */
    public void setIdentifierFormName(String loginInputName) {
        this.identifierFormName = loginInputName;
    }

    /**
     * Indicates if the login requests should be intercepted.
     * 
     * @param intercepting
     *            True if the login requests should be intercepted.
     */
    public void setInterceptingLogin(boolean intercepting) {
        this.interceptingLogin = intercepting;
    }

    /**
     * Indicates if the logout requests should be intercepted.
     * 
     * @param intercepting
     *            True if the logout requests should be intercepted.
     */
    public void setInterceptingLogout(boolean intercepting) {
        this.interceptingLogout = intercepting;
    }

    /**
     * Sets the URI path of the HTML login form to use to challenge the user.
     * 
     * @param loginFormPath
     *            The URI path of the HTML login form to use to challenge the
     *            user.
     */
    public void setLoginFormPath(String loginFormPath) {
        this.loginFormPath = loginFormPath;
    }

    /**
     * Sets the login URI path to intercept.
     * 
     * @param loginPath
     *            The login URI path to intercept.
     */
    public void setLoginPath(String loginPath) {
        this.loginPath = loginPath;
    }

    /**
     * Sets the logout URI path to intercept.
     * 
     * @param logoutPath
     *            The logout URI path to intercept.
     */
    public void setLogoutPath(String logoutPath) {
        this.logoutPath = logoutPath;
    }

    /**
     * Sets the maximum age of the log info cookie.
     *
     * <p>See {@link #getMaxCookieAge()} for the check done by the server.
     * 
     * @param timeout
     *            The maximum age of the log info cookie.
     * @see CookieSetting#setMaxAge(int)
     */
    public void setMaxCookieAge(int timeout) {
        this.maxCookieAge = timeout;
    }

    /**
     * Sets the name of the query parameter containing the URI to redirect the
     * browser to after login or logout.
     * 
     * @param redirectQueryName
     *            The name of the query parameter containing the URI to redirect
     *            the browser to after login or logout.
     */
    public void setRedirectQueryName(String redirectQueryName) {
        this.redirectQueryName = redirectQueryName;
    }

    /**
     * Sets the name of the HTML login form field containing the secret.
     * 
     * @param passwordInputName
     *            The name of the HTML login form field containing the secret.
     */
    public void setSecretFormName(String passwordInputName) {
        this.secretFormName = passwordInputName;
    }

}
