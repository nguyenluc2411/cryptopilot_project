package com.cryptopilot.ai.service;

import com.cryptopilot.ai.dto.response.AiKeyOverviewResponse;

/**
 * The keys of the AI Service on SCR-42 (UC-50): their state and what each spent. Implemented by
 * {@link com.cryptopilot.ai.service.impl.AiKeyServiceImpl}.
 *
 * <p>Rule: UC-50; ADR-004.
 */
public interface AiKeyService {

    /**
     * Every key with what it spent today and on every day counted, and the OpenRouter credit. When the AI Service does
     * not answer, the keys counted so far are listed with an UNKNOWN state.
     */
    AiKeyOverviewResponse overview();
}
