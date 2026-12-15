-- T-165 (D-173): one AI performance review is written in Vietnamese and English in the same call, so a row no longer
-- has a language; its review holds both, under "vi" and "en". A review is read back when the figures it would be written
-- from are the same, compared by their hash (facts_hash); the row still holds no figure (BR-51).
--
-- Rows written by T-163 hold one language: their review moves under that language's key, and they get no hash, so they
-- are never read back as current; the newest one of a filter is still shown as stale in its own language.

ALTER TABLE ai_performance_review ADD COLUMN facts_hash varchar(64);

UPDATE ai_performance_review
   SET review = jsonb_build_object(review_language, review)
 WHERE review IS NOT NULL;

ALTER TABLE ai_performance_review DROP CONSTRAINT ck_ai_performance_review_language;
ALTER TABLE ai_performance_review DROP COLUMN review_language;

CREATE INDEX idx_ai_performance_review_facts ON ai_performance_review (user_id, facts_hash);
CREATE INDEX idx_ai_performance_review_filter ON ai_performance_review (user_id, filter_key, created_at DESC);
