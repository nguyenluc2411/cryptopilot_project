package com.cryptopilot.ai.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cryptopilot.ai.model.enums.MessageStatus;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AiPerformanceReviewTest {

    @Test
    void BR50_aReviewStartsPending_andCompletesWithItsTextAndTokens() {
        AiPerformanceReview review = AiPerformanceReview.start(UUID.randomUUID(), "key", "hash", 3);

        assertThat(review.getStatus()).isEqualTo(MessageStatus.PENDING);
        assertThat(review.getFactsHash()).isEqualTo("hash");
        review.complete("{\"summary\":\"ok\"}", "gemini-test", 10, 5);

        assertThat(review.getStatus()).isEqualTo(MessageStatus.COMPLETED);
        assertThat(review.getReview()).isEqualTo("{\"summary\":\"ok\"}");
        assertThat(review.getModelName()).isEqualTo("gemini-test");
        assertThat(review.getOutputTokens()).isEqualTo(5);
    }

    @Test
    void BR50_onlyAPendingReview_isDecided() {
        AiPerformanceReview review = AiPerformanceReview.start(UUID.randomUUID(), "key", "hash", 1);
        review.fail();

        assertThat(review.getStatus()).isEqualTo(MessageStatus.FAILED);
        assertThatThrownBy(() -> review.complete("{}", "m", 1, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(review::fail).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void D169_aReviewIsAboutAtLeastOneTrade() {
        assertThatThrownBy(() -> AiPerformanceReview.start(UUID.randomUUID(), "key", "hash", 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
