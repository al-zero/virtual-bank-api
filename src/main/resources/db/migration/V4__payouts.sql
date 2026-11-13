-- Phase 4: withdrawals (payouts) through payment rails.

-- Where the money goes (e.g. a PayPal email), the provider's own status word (e.g. UNCLAIMED), and the second
-- ledger posting of a withdrawal: PAYOUT_SENT or PAYOUT_RETURNED. ledger_transaction_id holds the first one
-- (PAYOUT, the hold), so a completed withdrawal still always points at the money that left the account.
ALTER TABLE rail_transfers ADD destination NVARCHAR(200) NULL;
ALTER TABLE rail_transfers ADD provider_status VARCHAR(30) NULL;
ALTER TABLE rail_transfers ADD settle_transaction_id BIGINT NULL REFERENCES ledger_transactions(id);
GO

CREATE UNIQUE INDEX ux_rail_transfers_settle ON rail_transfers(settle_transaction_id)
    WHERE settle_transaction_id IS NOT NULL;
-- Withdrawals still waiting for the provider, for the status sweep.
CREATE INDEX ix_rail_transfers_open ON rail_transfers(direction, status) WHERE status = 'CREATED';
