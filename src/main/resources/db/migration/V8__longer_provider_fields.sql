-- Stripe Checkout session ids are longer than 64 characters, and its payment page links can pass 512.
-- The filtered index names provider_reference in its WHERE clause, so it has to go while the column changes.
DROP INDEX ux_rail_transfers_provider_ref ON rail_transfers;
ALTER TABLE rail_transfers ALTER COLUMN provider_reference VARCHAR(255) NULL;
ALTER TABLE rail_transfers ALTER COLUMN approval_url VARCHAR(2048) NULL;
CREATE UNIQUE INDEX ux_rail_transfers_provider_ref ON rail_transfers(rail, provider_reference)
    WHERE provider_reference IS NOT NULL;
