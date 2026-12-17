package com.cryptopilot.auth.controller;

import com.cryptopilot.auth.config.SessionCookieProperties;
import com.cryptopilot.auth.model.IssuedSession;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * Writes, reads and clears the cookie the web client's refresh token travels in, so that no script on
 * the page can read the token (D-174, answering Q-67).
 *
 * <p>It is transport and nothing else: which token is live, and what a refresh does, stay in the
 * service. It lives beside the controller because only the controller holds the HTTP exchange.
 *
 * <h2>The attributes</h2>
 *
 * <ul>
 *   <li>{@code HttpOnly}: the point of the change; script cannot read the value, so a cross-site
 *       scripting bug cannot carry the session away.
 *   <li>{@code Secure}: never over plain HTTP ({@link SessionCookieProperties}).
 *   <li>{@code SameSite=Strict}: a request started from another site never carries it, which is the
 *       first of the two guards against cross-site request forgery; the second is the
 *       {@link #TRANSPORT_HEADER} every cookie request must send.
 *   <li>{@code Path=/api/v1/auth}: sent to sign-in, refresh and sign-out only, never to the rest of the
 *       API or the WebSocket handshake.
 *   <li>{@code Max-Age}: until the refresh token expires when the sign-in asked to be remembered;
 *       absent otherwise, so the browser forgets it when it closes (SRS 3.2.3, Remember me).
 * </ul>
 *
 * <p>Rule: SRS 3.2.3, UC-03, UC-05; D-174; TECHNICAL_DESIGN section 7.15.
 *
 * <p>Reference: OWASP Foundation (2024). <i>Cross-Site Request Forgery Prevention Cheat Sheet</i>,
 * sections "SameSite Cookie Attribute" and "Employing Custom Request Headers for AJAX/API".
 */
@Component
class RefreshTokenCookie {

    /** The cookie's name. */
    static final String NAME = "cp_refresh";

    /**
     * The header that selects the cookie transport. A cross-site page cannot send a custom header
     * without a CORS preflight, which the CORS policy refuses for any origin it does not list.
     */
    static final String TRANSPORT_HEADER = "X-Session-Transport";

    /** The one value of {@link #TRANSPORT_HEADER}. */
    static final String COOKIE = "cookie";

    /** The mapping condition that routes a request to the cookie handlers. */
    static final String COOKIE_TRANSPORT = TRANSPORT_HEADER + "=" + COOKIE;

    private static final String PATH = "/api/v1/auth";

    private final SessionCookieProperties properties;

    private final Clock clock;

    RefreshTokenCookie(SessionCookieProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /** The refresh token the browser sent, if it sent one. */
    Optional<String> readFrom(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        return Arrays.stream(cookies)
                .filter(cookie -> NAME.equals(cookie.getName()))
                .map(Cookie::getValue)
                .filter(value -> !value.isBlank())
                .findFirst();
    }

    /** Sets the cookie to the session's refresh token, replacing any value written earlier. */
    void write(IssuedSession session, HttpServletResponse response) {
        ResponseCookie.ResponseCookieBuilder cookie = base(session.refreshToken());
        if (session.remembered()) {
            Duration left = Duration.between(clock.instant(), session.refreshTokenExpiresAt());
            cookie.maxAge(left.isNegative() ? Duration.ZERO : left);
        }
        response.setHeader(HttpHeaders.SET_COOKIE, cookie.build().toString());
    }

    /** Tells the browser to drop the cookie, replacing any value written earlier. */
    void clear(HttpServletResponse response) {
        response.setHeader(
                HttpHeaders.SET_COOKIE, base("").maxAge(Duration.ZERO).build().toString());
    }

    private ResponseCookie.ResponseCookieBuilder base(String value) {
        return ResponseCookie.from(NAME, value)
                .httpOnly(true)
                .secure(properties.secure())
                .sameSite("Strict")
                .path(PATH);
    }
}
