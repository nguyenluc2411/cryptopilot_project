package com.cryptopilot.ai.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.io.Resource;
import org.springframework.validation.annotation.Validated;

/**
 * The AI review of the performance, under {@code cryptopilot.ai.review} (D-169 (5)). The model and the temperature are
 * the active AI configuration's; the instructions are the review's own, since a review is not a chat answer.
 *
 * @param prompt the instructions, a text resource
 * @param maxOutputTokens the most tokens one review may use, both languages together (D-173 (1)), at least the
 *     active configuration's own limit
 * @param timeout how long the Trader waits for a review before it fails (MSG31, no quota used)
 */
@Validated
@ConfigurationProperties("cryptopilot.ai.review")
public record AiReviewProperties(
        @NotNull @DefaultValue("classpath:prompts/performance-review.txt")
        Resource prompt,

        @Min(256) @Max(8192) @DefaultValue("3000") int maxOutputTokens,
        @NotNull @DefaultValue("60s") Duration timeout) {}
