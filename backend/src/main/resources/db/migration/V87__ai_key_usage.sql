-- UC-50 (SCR-42): what each key of the AI Service has spent, for the administration page. One row per key, model and
-- day (UTC+7, the day the AI quota counts in, BR-50): the calls it answered and their tokens, and for OpenRouter what
-- they cost in US dollars (OpenRouter's own figure, one credit a dollar). A key is named by the AI Service as its
-- group and its last four characters ("news:ab12"); the key itself never reaches the backend (ADR-004). The page shows
-- today's row and the sum of every day, so nothing here is ever deleted or edited but by adding to it.

CREATE TABLE ai_key_usage (
    key_id        varchar(64)    NOT NULL,
    model_name    varchar(100)   NOT NULL,
    usage_date    date           NOT NULL,
    calls         integer        NOT NULL DEFAULT 0,
    input_tokens  bigint         NOT NULL DEFAULT 0,
    output_tokens bigint         NOT NULL DEFAULT 0,
    cost_amount   numeric(28, 8) NOT NULL DEFAULT 0,
    updated_at    timestamptz    NOT NULL,
    CONSTRAINT pk_ai_key_usage PRIMARY KEY (key_id, model_name, usage_date),
    CONSTRAINT ck_ai_key_usage_counts CHECK (calls >= 0 AND input_tokens >= 0 AND output_tokens >= 0
        AND cost_amount >= 0)
);
