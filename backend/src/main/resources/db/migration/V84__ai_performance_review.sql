-- T-163 (D-169 (5)): the AI review of a Trader's performance. One row per review asked: PENDING while the AI Service
-- writes it, COMPLETED with the review, or FAILED. A pending or completed row counts against the AI quota of its day
-- (BR-50); a failed one does not. A completed review is read back for the same filters, language and trade count
-- instead of being written again, which costs nothing. The row holds the review only, never the figures it was
-- written from (BR-51).

CREATE TABLE ai_performance_review (
    review_id      uuid         NOT NULL,
    user_id        uuid         NOT NULL,
    filter_key     varchar(255) NOT NULL,
    review_language varchar(16)  NOT NULL,
    trades         bigint       NOT NULL,
    review_status  varchar(32)  NOT NULL,
    review         jsonb,
    model_name     varchar(100),
    input_tokens   integer,
    output_tokens  integer,
    created_at     timestamptz  NOT NULL,
    updated_at     timestamptz  NOT NULL,
    version        bigint       NOT NULL DEFAULT 0,
    CONSTRAINT pk_ai_performance_review PRIMARY KEY (review_id),
    CONSTRAINT fk_ai_performance_review_user FOREIGN KEY (user_id) REFERENCES user_account (user_id),
    CONSTRAINT ck_ai_performance_review_status CHECK (review_status IN ('PENDING', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_ai_performance_review_language CHECK (review_language IN ('vi', 'en')),
    CONSTRAINT ck_ai_performance_review_trades CHECK (trades >= 1),
    CONSTRAINT ck_ai_performance_review_completed CHECK (review_status <> 'COMPLETED' OR review IS NOT NULL)
);

CREATE INDEX idx_ai_performance_review_user ON ai_performance_review (user_id, created_at DESC);
