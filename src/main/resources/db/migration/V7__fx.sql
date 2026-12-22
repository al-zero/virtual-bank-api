-- Phase 5: currency conversion between a customer's own accounts (e.g. AED to USD).
-- A quote fixes the rate for a short time. Converting uses it once: two ledger postings, one per currency, through
-- the bank's FX system account in each currency (customer AED -> FX AED, then FX USD -> customer USD), so every
-- currency still sums to zero on its own.
CREATE TABLE fx_quotes (
    id                      BIGINT IDENTITY(1,1) PRIMARY KEY,
    public_id               VARCHAR(36)    NOT NULL,
    user_id                 BIGINT         NOT NULL REFERENCES users(id),
    from_account_id         BIGINT         NOT NULL REFERENCES accounts(id),
    to_account_id           BIGINT         NOT NULL REFERENCES accounts(id),
    from_currency           VARCHAR(3)     NOT NULL,
    to_currency             VARCHAR(3)     NOT NULL,
    sell_amount             DECIMAL(19,4)  NOT NULL,
    buy_amount              DECIMAL(19,4)  NOT NULL,
    -- 1 unit of from_currency = rate units of to_currency, after any spread.
    rate                    DECIMAL(19,8)  NOT NULL,
    -- The market rate before the spread, and where it came from (LIVE or PEG).
    market_rate             DECIMAL(19,8)  NOT NULL,
    rate_source             VARCHAR(20)    NOT NULL,
    status                  VARCHAR(20)    NOT NULL,
    sell_transaction_id     BIGINT         NULL REFERENCES ledger_transactions(id),
    buy_transaction_id      BIGINT         NULL REFERENCES ledger_transactions(id),
    expires_at              DATETIME2      NOT NULL,
    completed_at            DATETIME2      NULL,
    created_at              DATETIME2      NOT NULL,
    version                 BIGINT         NOT NULL DEFAULT 0,
    CONSTRAINT uq_fx_quotes_public_id UNIQUE (public_id),
    CONSTRAINT ck_fx_quotes_amounts CHECK (sell_amount > 0 AND buy_amount > 0 AND rate > 0),
    CONSTRAINT ck_fx_quotes_currencies CHECK (from_currency <> to_currency),
    CONSTRAINT ck_fx_quotes_status CHECK (status IN ('QUOTED', 'COMPLETED')),
    CONSTRAINT ck_fx_quotes_completed CHECK (status <> 'COMPLETED'
        OR (sell_transaction_id IS NOT NULL AND buy_transaction_id IS NOT NULL))
);
CREATE INDEX ix_fx_quotes_user ON fx_quotes(user_id, id);
