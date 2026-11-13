-- Phase 3: double-entry ledger, system accounts, multi-currency accounts.

-- System accounts (the bank's own side of a posting, e.g. FUNDING) have no owner.
ALTER TABLE accounts DROP CONSTRAINT uq_accounts_user_currency;
ALTER TABLE accounts ALTER COLUMN user_id BIGINT NULL;
ALTER TABLE accounts ADD kind VARCHAR(20) NOT NULL CONSTRAINT df_accounts_kind DEFAULT 'CUSTOMER';
ALTER TABLE accounts ADD system_code VARCHAR(40) NULL;
GO

CREATE UNIQUE INDEX ux_accounts_user_currency ON accounts(user_id, currency) WHERE user_id IS NOT NULL;
CREATE UNIQUE INDEX ux_accounts_system_currency ON accounts(system_code, currency) WHERE system_code IS NOT NULL;
-- Customers can never be overdrawn; system accounts may go negative (money owed to the outside world).
ALTER TABLE accounts ADD CONSTRAINT ck_accounts_customer_balance CHECK (kind <> 'CUSTOMER' OR balance >= 0);
ALTER TABLE accounts ADD CONSTRAINT ck_accounts_owner CHECK (
    (kind = 'CUSTOMER' AND user_id IS NOT NULL AND system_code IS NULL)
    OR (kind = 'SYSTEM' AND user_id IS NULL AND system_code IS NOT NULL));

CREATE TABLE ledger_transactions (
    id                      BIGINT IDENTITY(1,1) PRIMARY KEY,
    reference               VARCHAR(24)    NOT NULL,
    type                    VARCHAR(20)    NOT NULL,
    currency                VARCHAR(3)     NOT NULL,
    amount                  DECIMAL(19,4)  NOT NULL,
    source_account_id       BIGINT         NOT NULL REFERENCES accounts(id),
    destination_account_id  BIGINT         NOT NULL REFERENCES accounts(id),
    description             NVARCHAR(140)  NULL,
    initiated_by            BIGINT         NULL REFERENCES users(id),
    idempotency_key         VARCHAR(64)    NULL,
    created_at              DATETIME2      NOT NULL,
    CONSTRAINT uq_ltx_reference UNIQUE (reference),
    CONSTRAINT ck_ltx_amount CHECK (amount > 0)
);
CREATE UNIQUE INDEX ux_ltx_idempotency ON ledger_transactions(initiated_by, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
-- Daily-limit sums: outgoing transfers from one account since midnight.
CREATE INDEX ix_ltx_source_created ON ledger_transactions(source_account_id, type, created_at);

-- Signed amounts: negative takes money out of the account, positive puts it in.
-- The entries of one transaction always sum to zero.
CREATE TABLE ledger_entries (
    id              BIGINT IDENTITY(1,1) PRIMARY KEY,
    transaction_id  BIGINT         NOT NULL REFERENCES ledger_transactions(id),
    account_id      BIGINT         NOT NULL REFERENCES accounts(id),
    amount          DECIMAL(19,4)  NOT NULL,
    balance_after   DECIMAL(19,4)  NOT NULL,
    created_at      DATETIME2      NOT NULL,
    CONSTRAINT ck_le_amount CHECK (amount <> 0)
);
CREATE INDEX ix_le_account ON ledger_entries(account_id, id);
CREATE INDEX ix_le_transaction ON ledger_entries(transaction_id);
GO

-- The ledger is append-only: corrections are new, reversing transactions.
CREATE TRIGGER trg_ledger_entries_immutable ON ledger_entries INSTEAD OF UPDATE, DELETE AS
BEGIN
    THROW 50001, 'ledger_entries is append-only', 1;
END;
GO

CREATE TRIGGER trg_ledger_transactions_immutable ON ledger_transactions INSTEAD OF UPDATE, DELETE AS
BEGIN
    THROW 50002, 'ledger_transactions is append-only', 1;
END;
GO
