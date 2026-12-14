package com.cryptopilot.ai.controller;

import com.cryptopilot.ai.dto.request.PerformanceReviewRequest;
import com.cryptopilot.ai.dto.response.PerformanceReviewResponse;
import com.cryptopilot.ai.service.PerformanceReviewService;
import com.cryptopilot.common.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The AI review of the caller's performance on SCR-23 (D-169 (5), T-163). Trader with {@code AI_PERFORMANCE_CONTEXT}.
 *
 * <p>Rule: BR-50, BR-51, BR-62; D-169 (5).
 */
@Tag(name = "AI performance review", description = "The AI review of the Trader's performance (SCR-23). Trader.")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
@RequestMapping("/api/v1/ai/performance-review")
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PerformanceReviewController {

    private final PerformanceReviewService reviews;

    @Operation(
            summary = "The review already written for these filters and trades",
            description = "Costs nothing. The filters are those of the performance dashboard.")
    @ApiResponse(responseCode = "200", description = "The review, `cached` true")
    @ApiResponse(responseCode = "204", description = "No review yet for these filters, language and trades")
    @ApiResponse(responseCode = "400", description = "MSG01 / MSG15: a filter is out of its range")
    @ApiResponse(responseCode = "401", description = "MSG44: no valid session")
    @ApiResponse(responseCode = "403", description = "MSG29: the plan has no AI review (PREMIUM only)")
    @GetMapping
    public ResponseEntity<PerformanceReviewResponse> latest(
            @AuthenticationPrincipal Jwt caller, @Valid @ParameterObject PerformanceReviewRequest request) {
        return reviews.latest(callerOf(caller), request)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @Operation(
            summary = "Review the performance over these filters",
            description = "Read back free when written already for the same filters, language and trades; otherwise"
                    + " written now for one question of the day's AI quota (BR-50). Behaviour and risk only: every"
                    + " point cites the codes of the figures it rests on.")
    @ApiResponse(responseCode = "200", description = "The review")
    @ApiResponse(responseCode = "400", description = "MSG01 / MSG15: a filter is out of its range")
    @ApiResponse(responseCode = "401", description = "MSG44: no valid session")
    @ApiResponse(responseCode = "403", description = "MSG29: the plan has no AI review (PREMIUM only)")
    @ApiResponse(responseCode = "409", description = "MSG43: no closed trade matches the filters")
    @ApiResponse(responseCode = "429", description = "MSG30: the AI quota of today is used up")
    @ApiResponse(responseCode = "503", description = "MSG31: the review could not be written; no quota used")
    @PostMapping
    public PerformanceReviewResponse review(
            @AuthenticationPrincipal Jwt caller, @Valid @ParameterObject PerformanceReviewRequest request) {
        return reviews.review(callerOf(caller), request);
    }

    private static UUID callerOf(Jwt caller) {
        return UUID.fromString(caller.getSubject());
    }
}
