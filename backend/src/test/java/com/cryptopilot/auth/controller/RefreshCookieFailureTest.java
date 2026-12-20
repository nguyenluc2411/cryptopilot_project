package com.cryptopilot.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.auth.config.SessionCookieProperties;
import com.cryptopilot.auth.service.AuthService;
import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.common.exception.GlobalExceptionHandler;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * What happens to the web client's refresh cookie when the service fails rather than answers: a
 * renewal that failed keeps it, a refused one and any sign-out drop it.
 *
 * <p>The service is a mock because the failure is the subject: a database that goes away in the middle
 * of a request. {@link AuthControllerTest} covers the same endpoints against the real one.
 *
 * <p>Rule: SRS 3.2.3, UC-05; D-174.
 */
class RefreshCookieFailureTest {

    private static final Cookie PRESENTED = new Cookie(RefreshTokenCookie.NAME, "a-live-token");

    private final AuthService authService = mock(AuthService.class);

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AuthController(
                    authService,
                    new RefreshTokenCookie(
                            new SessionCookieProperties(true),
                            Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC))))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    /** One passing server error must not sign anybody out: the token in the cookie still works. */
    @Test
    void D174_aRefreshThatFails_leavesTheCookieAlone() throws Exception {
        when(authService.refreshFromCookie("a-live-token"))
                .thenThrow(new DataAccessResourceFailureException("database down"));

        assertThat(setCookieOf("/api/v1/auth/refresh", 500)).isNull();
    }

    /** MSG44: the value no longer works, so the browser is told to forget it. */
    @Test
    void D174_aRefreshThatIsRefused_clearsTheCookie() throws Exception {
        when(authService.refreshFromCookie("a-live-token"))
                .thenThrow(new BusinessException(ErrorCode.SESSION_EXPIRED, "The session is over."));

        assertThat(setCookieOf("/api/v1/auth/refresh", 401))
                .startsWith(RefreshTokenCookie.NAME + "=;")
                .contains("Max-Age=0");
    }

    /** The person asked to leave: the browser gives the token up even when the server cannot record it. */
    @Test
    void D174_aLogoutThatFails_stillClearsTheCookie() throws Exception {
        doThrow(new DataAccessResourceFailureException("database down"))
                .when(authService)
                .logout(any(), any());

        assertThat(setCookieOf("/api/v1/auth/logout", 500))
                .startsWith(RefreshTokenCookie.NAME + "=;")
                .contains("Max-Age=0");
        verify(authService).logout("a-live-token", null);
    }

    private String setCookieOf(String path, int expectedStatus) throws Exception {
        return mvc.perform(post(path)
                        .header(RefreshTokenCookie.TRANSPORT_HEADER, RefreshTokenCookie.COOKIE)
                        .cookie(PRESENTED))
                .andExpect(status().is(expectedStatus))
                .andReturn()
                .getResponse()
                .getHeader(HttpHeaders.SET_COOKIE);
    }
}
