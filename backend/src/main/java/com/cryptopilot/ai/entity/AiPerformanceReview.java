package com.cryptopilot.ai.entity;

import com.cryptopilot.ai.model.enums.MessageStatus;
import com.cryptopilot.common.entity.BaseEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.util.Objects;
import java.util.UUID;
import lombok.Getter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * One AI review of a Trader's performance (AI_PERFORMANCE_REVIEW, D-169 (5)): PENDING while the AI Service writes it,
 * then COMPLETED with the review or FAILED. A pending or completed review counts against the AI quota of its day
 * (BR-50). It holds the review in both languages (D-173 (1)) and the hash of the figures it was written from, never the
 * figures themselves (BR-51).
 *
 * <p>Rule: BR-50, BR-51; D-169 (5), D-173.
 */
@Getter
@Entity
@Table(name = "ai_performance_review")
@AttributeOverride(name = "id", column = @Column(name = "review_id", nullable = false, updatable = false))
public class AiPerformanceReview extends BaseEntity {

    /** The longest filter key: six filters, two dates and two ids among them, fit well under it. */
    public static final int FILTER_KEY_MAX_LENGTH = 255;

    /** A SHA-256 hash in hexadecimal. */
    public static final int FACTS_HASH_LENGTH = 64;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "filter_key", nullable = false, length = FILTER_KEY_MAX_LENGTH, updatable = false)
    private String filterKey;

    /** The hash of the figures it was written from; {@code null} on a row written before T-165. */
    @Column(name = "facts_hash", length = FACTS_HASH_LENGTH, updatable = false)
    private String factsHash;

    @Column(name = "trades", nullable = false, updatable = false)
    private long trades;

    @Enumerated(EnumType.STRING)
    @Column(name = "review_status", nullable = false, length = 32)
    private MessageStatus status;

    /** The review as JSON, one object per language; {@code null} until it is complete. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "review")
    private String review;

    @Column(name = "model_name", length = 100)
    private String modelName;

    @Column(name = "input_tokens")
    private Integer inputTokens;

    @Column(name = "output_tokens")
    private Integer outputTokens;

    protected AiPerformanceReview() {}

    private AiPerformanceReview(UUID userId, String filterKey, String factsHash, long trades) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.filterKey = Objects.requireNonNull(filterKey, "filterKey must not be null");
        this.factsHash = Objects.requireNonNull(factsHash, "factsHash must not be null");
        if (trades < 1) {
            throw new IllegalArgumentException("a review is about at least one trade");
        }
        this.trades = trades;
        this.status = MessageStatus.PENDING;
    }

    /** A review asked for, PENDING until it is written or fails. */
    public static AiPerformanceReview start(UUID userId, String filterKey, String factsHash, long trades) {
        return new AiPerformanceReview(userId, filterKey, factsHash, trades);
    }

    /** Stores the written review. Only a pending review completes. */
    public void complete(String review, String modelName, int inputTokens, int outputTokens) {
        requirePending();
        this.review = Objects.requireNonNull(review, "review must not be null");
        this.modelName = modelName;
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.status = MessageStatus.COMPLETED;
    }

    /** The review was not written; it uses no quota (BR-50). Only a pending review fails. */
    public void fail() {
        requirePending();
        this.status = MessageStatus.FAILED;
    }

    private void requirePending() {
        if (status != MessageStatus.PENDING) {
            throw new IllegalStateException("the review is already " + status);
        }
    }
}
