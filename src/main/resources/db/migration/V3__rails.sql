-- Phase 4: money moving in and out through external payment rails (PayPal first).

-- One row per pay-in or payout attempt with a provider. Money only moves in the ledger when a row
-- reaches COMPLETED, and the ledger transaction is linked here.
CREATE TABLE rail_transfers (
    id                     BIGINT IDENTITY(1,1) PRIMARY KEY,
    public_id              VARCHAR(36)    NOT NULL,
    user_id                BIGINT         NOT NULL REFERENCES users(id),
    account_id             BIGINT         NOT NULL REFERENCES accounts(id),
    rail                   VARCHAR(20)    NOT NULL,
    direction              VARCHAR(3)     NOT NULL,
    amount                 DECIMAL(19,4)  NOT NULL,
    currency               VARCHAR(3)     NOT NULL,
    status                 VARCHAR(20)    NOT NULL,
    idempotency_key        VARCHAR(64)    NULL,
    -- The provider's id for the whole attempt (PayPal order id) and for the money movement (capture id).
    provider_reference     VARCHAR(64)    NULL,
    provider_capture_id    VARCHAR(64)    NULL,
    approval_url           VARCHAR(512)   NULL,
    failure_reason         NVARCHAR(200)  NULL,
    ledger_transaction_id  BIGINT         NULL REFERENCES ledger_transactions(id),
    version                BIGINT         NOT NULL CONSTRAINT df_rail_transfers_version DEFAULT 0,
    created_at             DATETIME2      NOT NULL,
    updated_at             DATETIME2      NOT NULL,
    CONSTRAINT uq_rail_transfers_public_id UNIQUE (public_id),
    CONSTRAINT ck_rail_transfers_amount CHECK (amount > 0),
    CONSTRAINT ck_rail_transfers_direction CHECK (direction IN ('IN', 'OUT')),
    CONSTRAINT ck_rail_transfers_status CHECK (status IN ('CREATED', 'COMPLETED', 'FAILED', 'CANCELLED')),
    -- A completed movement always points at the ledger transaction that moved the money.
    CONSTRAINT ck_rail_transfers_ledger CHECK (status <> 'COMPLETED' OR ledger_transaction_id IS NOT NULL)
);
-- A retried request with the same key returns the first attempt instead of starting a second one.
CREATE UNIQUE INDEX ux_rail_transfers_idempotency ON rail_transfers(user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
-- Webhooks and redirects find the attempt by the provider's id.
CREATE UNIQUE INDEX ux_rail_transfers_provider_ref ON rail_transfers(rail, provider_reference)
    WHERE provider_reference IS NOT NULL;
-- A capture can credit the ledger once only.
CREATE UNIQUE INDEX ux_rail_transfers_capture ON rail_transfers(rail, provider_capture_id)
    WHERE provider_capture_id IS NOT NULL;
CREATE UNIQUE INDEX ux_rail_transfers_ledger ON rail_transfers(ledger_transaction_id)
    WHERE ledger_transaction_id IS NOT NULL;
CREATE INDEX ix_rail_transfers_user ON rail_transfers(user_id, id);

-- Every verified webhook, once. A redelivery of the same event id is ignored after it was processed.
CREATE TABLE provider_events (
    id            BIGINT IDENTITY(1,1) PRIMARY KEY,
    provider      VARCHAR(20)    NOT NULL,
    event_id      VARCHAR(100)   NOT NULL,
    event_type    VARCHAR(100)   NOT NULL,
    payload       NVARCHAR(MAX)  NOT NULL,
    received_at   DATETIME2      NOT NULL,
    processed_at  DATETIME2      NULL,
    CONSTRAINT uq_provider_events UNIQUE (provider, event_id)
);
