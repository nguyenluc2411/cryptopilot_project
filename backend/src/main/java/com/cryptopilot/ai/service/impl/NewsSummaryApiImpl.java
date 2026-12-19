package com.cryptopilot.ai.service.impl;

import com.cryptopilot.ai.NewsSummaryApi;
import com.cryptopilot.ai.NewsSummaryRequest;
import com.cryptopilot.ai.NewsSummaryResult;
import com.cryptopilot.ai.client.AiServiceClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * {@link NewsSummaryApi} over the AI Service client. What to send and what to keep is the news module's (NSF-11), the
 * call itself the AI Service's. The one thing added here is whether the paid backup may answer when every free key
 * fails, which the administrator decides ({@link NewsBackupAllowance}); the news module never knows of it.
 *
 * <p>Rule: NSF-11, UC-50; ADR-004.
 */
@Service
@RequiredArgsConstructor
public class NewsSummaryApiImpl implements NewsSummaryApi {

    private final AiServiceClient client;
    private final NewsBackupAllowance backup;

    @Override
    public NewsSummaryResult summarize(NewsSummaryRequest request) {
        return client.summarizeNews(request, backup.allowsAnother());
    }
}
