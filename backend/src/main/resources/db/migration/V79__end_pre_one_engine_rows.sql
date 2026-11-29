-- RF-33 / RF-35 (PR #120 review, F2): end what the plans' own engine left open. V77 said that rows opened before it
-- (no paper link) "are closed by that engine as before"; that is not so: the one engine (D-117) removed the old fill
-- and exit code, so nothing fills those plans or closes those records any more. They would stay ACTIVE and OPEN for
-- ever, answer 409 on close and level changes, and count toward ACTIVE_PLAN_MAX and the open risk (BR-29).
--
-- 1. An ACTIVE plan that never placed a paper order (no trade_order names it) was activated by the old engine: it is
--    CANCELLED now, as a Trader's cancel would leave it.
-- 2. An OPEN SIMULATED record with no paper link was opened by the old engine: it is closed MANUAL at its own entry
--    price, so its result is 0 less its entry fee. close_reason has no SYSTEM value and trade_status no other terminal
--    value, so MANUAL and CLOSED are the closest that exist. Such a record is no trade the Trader closed: it is marked
--    excluded_from_stats, which the performance figures (SCR-23, BR-41) and the learning data (BR-70) leave out, so
--    its entry fee does not show as a loss. A record of the old engine that closed on its own keeps counting.
--
-- Data quality refactoring: Ambler, S. & Sadalage, P. (2006). Refactoring Databases, ch. 5. Earlier migrations are not
-- edited.

UPDATE trading_plan p
   SET plan_status = 'CANCELLED',
       cancelled_at = now(),
       updated_at = now(),
       version = p.version + 1
 WHERE p.plan_status = 'ACTIVE'
   AND NOT EXISTS (SELECT 1 FROM trade_order o WHERE o.plan_id = p.plan_id);

ALTER TABLE trading_journal
    ADD COLUMN excluded_from_stats boolean NOT NULL DEFAULT false;

UPDATE trading_journal j
   SET trade_status = 'CLOSED',
       exit_price = j.entry_price,
       exit_time = now(),
       close_reason = 'MANUAL',
       realized_pnl = 0,
       fee_amount = coalesce(j.entry_fee_amount, 0),
       excluded_from_stats = true,
       updated_at = now(),
       version = j.version + 1
 WHERE j.trade_status = 'OPEN'
   AND j.source = 'SIMULATED'
   AND j.paper_order_id IS NULL
   AND j.paper_position_id IS NULL;
