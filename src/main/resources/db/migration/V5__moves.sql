-- Phase 5: moving money between rails in one step (e.g. PayPal in, EcoCash out).
-- A move is a top-up that knows where the money goes next. When the top-up completes, the bank starts the
-- onward withdrawal itself; onward_transfer_id points at it. If it cannot start (limits, rail switched off),
-- onward_note says why and the money stays in the customer's account.
ALTER TABLE rail_transfers ADD onward_rail VARCHAR(20) NULL;
ALTER TABLE rail_transfers ADD onward_destination NVARCHAR(200) NULL;
ALTER TABLE rail_transfers ADD onward_transfer_id BIGINT NULL REFERENCES rail_transfers(id);
ALTER TABLE rail_transfers ADD onward_note NVARCHAR(200) NULL;
GO

CREATE UNIQUE INDEX ux_rail_transfers_onward ON rail_transfers(onward_transfer_id)
    WHERE onward_transfer_id IS NOT NULL;
-- Moves whose money arrived but whose onward leg has not started yet, for the sweep.
CREATE INDEX ix_rail_transfers_onward_open ON rail_transfers(status, onward_rail)
    WHERE onward_rail IS NOT NULL AND onward_transfer_id IS NULL AND onward_note IS NULL;
