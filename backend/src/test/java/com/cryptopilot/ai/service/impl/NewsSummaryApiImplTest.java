package com.cryptopilot.ai.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cryptopilot.ai.NewsSummaryRequest;
import com.cryptopilot.ai.NewsSummaryResult;
import com.cryptopilot.ai.client.AiServiceClient;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The news module's way into the AI Service hands the request to the client as it is and its answer back, saying
 * whether the paid backup may answer as the administrator's switch and today's allowance decide.
 *
 * <p>Rule: NSF-11, UC-50; ADR-004.
 */
class NewsSummaryApiImplTest {

    @ParameterizedTest(name = "backup allowed: {0}")
    @ValueSource(booleans = {true, false})
    void NSF11_theRequestGoesToTheAiService_withWhetherTheBackupMayAnswer_andItsAnswerComesBack(boolean allowed) {
        AiServiceClient client = mock(AiServiceClient.class);
        NewsBackupAllowance backup = mock(NewsBackupAllowance.class);
        NewsSummaryRequest request = new NewsSummaryRequest("m", "p", 0.2, 256, "t", "s", "x", null);
        NewsSummaryResult result = new NewsSummaryResult("title", "summary", "NEUTRAL", "m", 10, 5);
        when(backup.allowsAnother()).thenReturn(allowed);
        when(client.summarizeNews(request, allowed)).thenReturn(result);

        assertThat(new NewsSummaryApiImpl(client, backup).summarize(request)).isSameAs(result);
    }
}
