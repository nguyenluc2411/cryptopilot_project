package com.cryptopilot.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The one setting of the cookie the web client's refresh token travels in.
 *
 * <p>{@code secure} is on by default and stays on in every deployment: the cookie carries a credential,
 * so it must never cross plain HTTP. Browsers treat {@code http://localhost} as a secure context and
 * keep a {@code Secure} cookie there too, so local development needs no change; the switch exists only
 * for a browser that does not, and is not something any shipped profile sets.
 *
 * <p>Rule: D-174; TECHNICAL_DESIGN section 7.15.
 *
 * <p>Reference: Bingler, S., West, M. &amp; Wilander, J. (2024). <i>Cookies: HTTP State Management
 * Mechanism</i> (draft-ietf-httpbis-rfc6265bis), sections 4.1.2.5 ({@code Secure}), 4.1.2.6
 * ({@code HttpOnly}) and 4.1.2.7 ({@code SameSite}). IETF.
 *
 * @param secure whether the cookie carries the {@code Secure} attribute
 */
@ConfigurationProperties(prefix = "cryptopilot.auth.session-cookie")
public record SessionCookieProperties(@DefaultValue("true") boolean secure) {}
