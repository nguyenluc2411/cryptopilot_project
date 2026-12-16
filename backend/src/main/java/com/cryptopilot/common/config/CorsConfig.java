package com.cryptopilot.common.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * The CORS policy of every path, REST and the STOMP handshake alike, from {@link CorsProperties}. Applied by the
 * security chain ({@code http.cors(...)}), which picks up the bean by its name, so a preflight is answered before
 * authorization and a request from an origin not on the list is refused with 403.
 *
 * <p>Credentials allowed, for one cookie only: the web client's refresh token, scoped to {@code /api/v1/auth}
 * (D-174). Every other path still takes a bearer token in a header. Allowing credentials is safe because the
 * origins are an explicit list, never {@code *}; a page on any other origin is refused the preflight, and with it
 * the {@code X-Session-Transport} header a cookie request must carry. On a deployment where the web and the API share
 * one origin no preflight happens at all.
 *
 * <p>Rule: TECHNICAL_DESIGN 5.3; D-174.
 *
 * <p>Reference: WHATWG. <i>Fetch Standard</i>, "CORS protocol"; RFC 6266, <i>Use of the Content-Disposition Header
 * Field in HTTP</i> (the file name of an export).
 */
@Configuration
@EnableConfigurationProperties(CorsProperties.class)
public class CorsConfig {

    static final List<String> METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

    static final List<String> REQUEST_HEADERS =
            List.of("Authorization", "Content-Type", "Accept", "X-Correlation-Id", "X-Session-Transport");

    // The audit log says when a result was cut (UC-52), which a web client on another origin must be able to read;
    // so is the file name of an export.
    static final List<String> EXPOSED_HEADERS =
            List.of("X-Correlation-Id", "Retry-After", "X-Result-Truncated", "X-Total-Count", "Content-Disposition");

    @Bean
    CorsConfigurationSource corsConfigurationSource(CorsProperties properties) {
        CorsConfiguration policy = new CorsConfiguration();
        // Patterns, so that the local-development "http://localhost:*" works; production entries are exact.
        policy.setAllowedOriginPatterns(properties.allowedOrigins());
        policy.setAllowedMethods(METHODS);
        policy.setAllowedHeaders(REQUEST_HEADERS);
        policy.setExposedHeaders(EXPOSED_HEADERS);
        policy.setAllowCredentials(true);
        policy.setMaxAge(Duration.ofHours(1));
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", policy);
        return source;
    }
}
