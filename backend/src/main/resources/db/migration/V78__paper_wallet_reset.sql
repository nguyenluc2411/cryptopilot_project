-- Reset of a demo wallet (D-86 / Q-T5 revised 2026-11-28): a PRO or PREMIUM Trader may set one wallet, Spot or
-- Futures, back to its opening grant a number of times per paid period, as Binance Demo Trading resets each account
-- on its own. The wallet must hold no working order, and the Futures wallet no open position. Nothing is deleted: the
-- orders, fills, positions and journal stay, and the balances move back to the grant through ledger rows of type
-- RESET that point at the reset.

CREATE TABLE wallet_reset (
    reset_id      uuid         NOT NULL,
    user_id       uuid         NOT NULL,
    wallet_type   varchar(16)  NOT NULL,
    -- The start of the paid period the reset counts against (the last payment for a subscription).
    period_start  timestamptz  NOT NULL,
    reset_at      timestamptz  NOT NULL,
    -- The wallet's worth in USDT just before and just after: the difference came in by the reset, so the PnL of the
    -- day leaves it out, as it leaves out a transfer (TR-28).
    worth_before_amount  numeric(28,8)  NOT NULL,
    worth_after_amount   numeric(28,8)  NOT NULL,
    created_at    timestamptz  NOT NULL,
    updated_at    timestamptz  NOT NULL,
    version       bigint       NOT NULL DEFAULT 0,
    CONSTRAINT pk_wallet_reset PRIMARY KEY (reset_id),
    CONSTRAINT fk_wallet_reset_user FOREIGN KEY (user_id) REFERENCES user_account (user_id),
    CONSTRAINT ck_wallet_reset_wallet_type CHECK (wallet_type IN ('SPOT', 'FUTURES')),
    CONSTRAINT ck_wallet_reset_period CHECK (period_start <= reset_at)
);

-- The Trader's resets of a period are counted from it, and the foreign key is served by its leading column.
CREATE INDEX idx_wallet_reset_user_at ON wallet_reset (user_id, reset_at);

ALTER TABLE wallet_ledger_entry DROP CONSTRAINT ck_wallet_ledger_entry_entry_type;
ALTER TABLE wallet_ledger_entry
    ADD CONSTRAINT ck_wallet_ledger_entry_entry_type CHECK (entry_type IN (
        'INITIAL_GRANT', 'TRADE', 'FEE', 'REALIZED_PNL', 'FUNDING_FEE', 'TRANSFER', 'LIQUIDATION_FEE',
        'INSURANCE_COVER', 'RESET'));
ALTER TABLE wallet_ledger_entry DROP CONSTRAINT ck_wallet_ledger_entry_ref_type;
ALTER TABLE wallet_ledger_entry
    ADD CONSTRAINT ck_wallet_ledger_entry_ref_type
        CHECK (ref_type IS NULL OR ref_type IN ('ORDER', 'FILL', 'TRANSFER', 'USER', 'POSITION', 'FUNDING', 'RESET'));
