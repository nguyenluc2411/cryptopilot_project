package com.cryptopilot.ai.controller;

import com.cryptopilot.ai.dto.response.AiKeyOverviewResponse;
import com.cryptopilot.ai.service.AiKeyService;
import com.cryptopilot.common.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The keys of the AI Service on SCR-42 (UC-50), Admin only by the {@code /api/v1/admin/**} rule of the security chain.
 * Read only: the keys themselves stay in the AI Service's environment (ADR-004).
 *
 * <p>Rule: UC-50; ADR-004; SRS 3.11.7.
 */
@Tag(name = "Admin: AI keys", description = "The state and use of the AI Service's keys, SCR-42 (UC-50).")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
@RequestMapping("/api/v1/admin/ai-keys")
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class AdminAiKeyController {

    private final AiKeyService service;

    @Operation(
            summary = "Every key of the AI Service by its last four characters: its state, what it spent today and"
                    + " on every day counted, and the OpenRouter credit (SCR-42)")
    @ApiResponse(responseCode = "200", description = "The keys; every state UNKNOWN when the AI Service is down")
    @GetMapping
    public AiKeyOverviewResponse overview() {
        return service.overview();
    }
}
