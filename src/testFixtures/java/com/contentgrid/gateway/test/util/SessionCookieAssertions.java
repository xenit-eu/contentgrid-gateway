package com.contentgrid.gateway.test.util;

import static org.assertj.core.api.Assertions.assertThat;

import lombok.experimental.UtilityClass;
import org.springframework.http.ResponseCookie;
import org.springframework.util.MultiValueMap;

/**
 * Asserts on the response cookies, and verifies the attributes of the session cookie.
 */
@UtilityClass
public final class SessionCookieAssertions {

    public static final String SESSION_COOKIE_NAME = "__Host-Http-SESSION";

    /**
     * Asserts that the response sets exactly one cookie: a hardened session cookie with a non-empty value.
     *
     * @return the session cookie
     */
    public ResponseCookie assertOnlyHardenedSessionCookie(MultiValueMap<String, ResponseCookie> cookies) {
        // fail on any cookie that is not the session cookie, so new cookies get reviewed
        assertThat(cookies).containsOnlyKeys(SESSION_COOKIE_NAME);
        var values = cookies.get(SESSION_COOKIE_NAME);
        assertThat(values).hasSize(1);

        var cookie = values.getFirst();
        assertThat(cookie).isNotNull();
        // Secure: only send session cookie over HTTPS
        assertThat(cookie.isSecure()).isTrue();
        // HttpOnly: session cookie should not be accessible to javascript
        assertThat(cookie.isHttpOnly()).isTrue();
        // no Path: path separation is not a security measure
        assertThat(cookie.getPath()).isEqualTo("/");
        // no Domain: session cookie should not be accessible to subdomains
        assertThat(cookie.getDomain()).isNull();
        // Lax: the OIDC callback is a top-level cross-site navigation from the IdP
        assertThat(cookie.getSameSite()).isEqualTo("Lax");
        // no Max-Age/Expires: cookie is deleted when the browser session ends
        assertThat(cookie.getMaxAge()).isNegative();
        // Session cookie has a non-empty value
        assertThat(cookie.getValue()).isNotEmpty();
        return cookie;
    }
}
