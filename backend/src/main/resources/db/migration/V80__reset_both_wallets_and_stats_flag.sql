-- PR #120 review round 2: V78 and V79 were pushed (76e5487) before two changes of the review, and a database may have
-- run them as they were. Flyway refuses an applied migration whose content changed, so both stay as first pushed and
-- the changes come here.
--
-- 1. One reset of both demo wallets (D-86 / Q-T5 revised 2026-11-29): a reset sets Spot and Futures back to their
--    grants together and counts once, so wallet_reset keeps each wallet's worth before and after instead of one
--    wallet's. A row V78 stored was one wallet's reset: that wallet takes the worth it stored, the other 0 before and
--    after, so what the reset brought in (after less before) stays the same for each wallet.
-- 2. The records V79 closed for the old plan engine are no trade of the Trader's: excluded_from_stats keeps them out of
--    the journal list, the performance figures (SCR-20, SCR-23, BR-41) and the learning data (BR-70), so an entry fee
--    does not show as a loss. They are found by what V79 wrote: a SIMULATED record with no paper link, CLOSED MANUAL
--    at its own entry price with no result and its entry fee as its only fee. A record the old engine closed on its
--    own carried an exit fee or a result, and keeps counting.
--
-- Data quality refactoring: Ambler, S. & Sadalage, P. (2006). Refactoring Databases, ch. 5. Earlier migrations are not
-- edited.

ALTER TABLE wallet_reset
    ADD COLUMN worth_before_spot_amount     numeric(28,8),
    ADD COLUMN worth_after_spot_amount      numeric(28,8),
    ADD COLUMN worth_before_futures_amount  numeric(28,8),
    ADD COLUMN worth_after_futures_amount   numeric(28,8);

UPDATE wallet_reset
   SET worth_before_spot_amount    = CASE WHEN wallet_type = 'SPOT' THEN worth_before_amount ELSE 0 END,
       worth_after_spot_amount     = CASE WHEN wallet_type = 'SPOT' THEN worth_after_amount ELSE 0 END,
       worth_before_futures_amount = CASE WHEN wallet_type = 'FUTURES' THEN worth_before_amount ELSE 0 END,
       worth_after_futures_amount  = CASE WHEN wallet_type = 'FUTURES' THEN worth_after_amount ELSE 0 END;

ALTER TABLE wallet_reset
    ALTER COLUMN worth_before_spot_amount SET NOT NULL,
    ALTER COLUMN worth_after_spot_amount SET NOT NULL,
    ALTER COLUMN worth_before_futures_amount SET NOT NULL,
    ALTER COLUMN worth_after_futures_amount SET NOT NULL,
    DROP CONSTRAINT ck_wallet_reset_wallet_type,
    DROP COLUMN wallet_type,
    DROP COLUMN worth_before_amount,
    DROP COLUMN worth_after_amount;

ALTER TABLE trading_journal
    ADD COLUMN excluded_from_stats boolean NOT NULL DEFAULT false;

UPDATE trading_journal j
   SET excluded_from_stats = true
 WHERE j.source = 'SIMULATED'
   AND j.paper_order_id IS NULL
   AND j.paper_position_id IS NULL
   AND j.trade_status = 'CLOSED'
   AND j.close_reason = 'MANUAL'
   AND j.realized_pnl = 0
   AND j.exit_price = j.entry_price
   AND j.fee_amount = coalesce(j.entry_fee_amount, 0);
