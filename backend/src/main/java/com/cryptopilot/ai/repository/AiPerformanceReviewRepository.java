package com.cryptopilot.ai.repository;

import com.cryptopilot.ai.entity.AiPerformanceReview;
import com.cryptopilot.ai.model.enums.MessageStatus;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** The performance reviews (D-169 (5)). */
public interface AiPerformanceReviewRepository extends JpaRepository<AiPerformanceReview, UUID> {

    /** The latest review in {@code status} for the same filters, language and trade count: the cache. */
    Optional<AiPerformanceReview> findFirstByUserIdAndFilterKeyAndLanguageAndTradesAndStatusOrderByCreatedAtDesc(
            UUID userId, String filterKey, String language, long trades, MessageStatus status);
}
