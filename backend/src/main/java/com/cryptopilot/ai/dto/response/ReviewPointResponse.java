package com.cryptopilot.ai.dto.response;

import java.util.List;

/**
 * One point of a performance review and the codes of the figures it cites (D-169 (5)).
 *
 * @param text the point
 * @param evidence the codes of the figures it rests on, e.g. {@code LESSON_STOP_WIDENED_AMOUNT}
 */
public record ReviewPointResponse(String text, List<String> evidence) {}
