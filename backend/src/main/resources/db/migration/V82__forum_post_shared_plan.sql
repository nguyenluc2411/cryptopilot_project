-- T-154 (D-165, A-69): a Trader's post may carry one of the Trader's own plans. plan_snapshot holds what the plan
-- showed when it was shared (levels and ratios, no amount) and is written once; the outcome of the plan is read from
-- trading and journal each time and is not stored here.
--
-- The two columns are set together or not at all. A plan is shared by at most one post that is not deleted, so
-- deleting the post lets its author share the plan again; the partial unique index also settles two shares that race.
-- Plans are never deleted, so the foreign key cannot block a delete; the plain index on plan_id is the child-side
-- index every foreign key gets, which the partial unique index (with its predicate) is not.
--
-- Earlier migrations are not edited.

ALTER TABLE forum_post
    ADD COLUMN plan_id       uuid,
    ADD COLUMN plan_snapshot jsonb,
    ADD CONSTRAINT fk_forum_post_plan FOREIGN KEY (plan_id) REFERENCES trading_plan (plan_id),
    ADD CONSTRAINT ck_forum_post_plan_snapshot CHECK ((plan_id IS NULL) = (plan_snapshot IS NULL));

CREATE UNIQUE INDEX uq_forum_post_shared_plan ON forum_post (plan_id)
    WHERE plan_id IS NOT NULL AND post_status <> 'DELETED';

CREATE INDEX idx_forum_post_plan ON forum_post (plan_id);
