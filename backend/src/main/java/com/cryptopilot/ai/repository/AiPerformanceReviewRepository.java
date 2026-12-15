package com.cryptopilot.ai.repository;

import com.cryptopilot.ai.entity.AiPerformanceReview;
import com.cryptopilot.ai.model.enums.MessageStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** The performance reviews (D-169 (5), D-173). */
public interface AiPerformanceReviewRepository extends JpaRepository<AiPerformanceReview, UUID> {

    /** The latest review in {@code status} written from the same figures: the cache (D-173 (2)). */
    Optional<AiPerformanceReview> findFirstByUserIdAndFactsHashAndStatusOrderByCreatedAtDesc(
            UUID userId, String factsHash, MessageStatus status);

    /**
     * The latest reviews in {@code status} of the same filters, whatever their figures, the newest first: the first one
     * in the language asked for is shown as stale (D-173 (2)). Rows written before T-165 hold one language each.
     */
    List<AiPerformanceReview> findTop10ByUserIdAndFilterKeyAndStatusOrderByCreatedAtDesc(
            UUID userId, String filterKey, MessageStatus status);
}
