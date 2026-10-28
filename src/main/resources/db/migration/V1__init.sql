CREATE TABLE users (
                       id                  BIGINT IDENTITY(1,1) PRIMARY KEY,
                       full_name           NVARCHAR(120)  NOT NULL,
                       email               VARCHAR(254)   NOT NULL,
                       mobile              VARCHAR(20)    NOT NULL,
                       password_hash       VARCHAR(100)   NOT NULL,
                       status              VARCHAR(20)    NOT NULL,
                       failed_attempts     INT            NOT NULL DEFAULT 0,
                       locked_until        DATETIME2      NULL,
                       email_verified_at   DATETIME2      NULL,
                       mobile_verified_at  DATETIME2      NULL,
                       tier                VARCHAR(20)    NOT NULL DEFAULT 'BASIC',
                       pin_hash            VARCHAR(100)   NULL,
                       pin_failed_attempts INT            NOT NULL DEFAULT 0,
                       pin_locked_until    DATETIME2      NULL,
                       created_at          DATETIME2      NOT NULL,
                       CONSTRAINT uq_users_email  UNIQUE (email),
                       CONSTRAINT uq_users_mobile UNIQUE (mobile)
);

CREATE TABLE verification_tokens (
                                     id          BIGINT IDENTITY(1,1) PRIMARY KEY,
                                     user_id     BIGINT        NOT NULL REFERENCES users(id),
                                     type        VARCHAR(30)   NOT NULL,
                                     token_hash  VARCHAR(64)   NOT NULL,
                                     attempts    INT           NOT NULL DEFAULT 0,
                                     expires_at  DATETIME2     NOT NULL,
                                     used_at     DATETIME2     NULL,
                                     created_at  DATETIME2     NOT NULL
);
CREATE INDEX ix_vt_hash ON verification_tokens(token_hash);
CREATE INDEX ix_vt_user_type ON verification_tokens(user_id, type, created_at);

CREATE TABLE refresh_tokens (
                                id            BIGINT IDENTITY(1,1) PRIMARY KEY,
                                user_id       BIGINT        NOT NULL REFERENCES users(id),
                                token_hash    VARCHAR(64)   NOT NULL,
                                expires_at    DATETIME2     NOT NULL,
                                revoked_at    DATETIME2     NULL,
                                replaced_by   BIGINT        NULL,
                                device_label  VARCHAR(200)  NULL,
                                ip            VARCHAR(64)   NULL,
                                created_at    DATETIME2     NOT NULL
);
CREATE UNIQUE INDEX ux_rt_hash ON refresh_tokens(token_hash);
CREATE INDEX ix_rt_user ON refresh_tokens(user_id);

CREATE TABLE accounts (
                          id              BIGINT IDENTITY(1,1) PRIMARY KEY,
                          user_id         BIGINT         NOT NULL REFERENCES users(id),
                          account_number  VARCHAR(10)    NOT NULL,
                          currency        VARCHAR(3)     NOT NULL,
                          status          VARCHAR(20)    NOT NULL,
                          balance         DECIMAL(19,4)  NOT NULL DEFAULT 0,
                          version         BIGINT         NOT NULL DEFAULT 0,
                          created_at      DATETIME2      NOT NULL,
                          CONSTRAINT uq_accounts_number UNIQUE (account_number),
                          CONSTRAINT uq_accounts_user_currency UNIQUE (user_id, currency)
);

CREATE TABLE audit_events (
                              id          BIGINT IDENTITY(1,1) PRIMARY KEY,
                              user_id     BIGINT         NULL,
                              event_type  VARCHAR(40)    NOT NULL,
                              ip          VARCHAR(64)    NULL,
                              user_agent  VARCHAR(300)   NULL,
                              details     VARCHAR(500)   NULL,
                              created_at  DATETIME2      NOT NULL
);
CREATE INDEX ix_audit_user ON audit_events(user_id, created_at);

CREATE TABLE outbox_events (
                               id            BIGINT IDENTITY(1,1) PRIMARY KEY,
                               event_type    VARCHAR(80)    NOT NULL,
                               aggregate_id  VARCHAR(40)    NOT NULL,
                               payload       VARCHAR(MAX)   NOT NULL,
    created_at    DATETIME2      NOT NULL,
    published_at  DATETIME2      NULL
);
CREATE INDEX ix_outbox_unpublished ON outbox_events(published_at, id);
-- CREATE TABLE users (
--     id                  BIGINT IDENTITY(1,1) PRIMARY KEY,
--     full_name           NVARCHAR(120)  NOT NULL,
--     email               NVARCHAR(254)  NOT NULL,
--     mobile              NVARCHAR(20)   NOT NULL,
--     password_hash       NVARCHAR(100)  NOT NULL,
--     status              VARCHAR(20)    NOT NULL,
--     failed_attempts     INT            NOT NULL DEFAULT 0,
--     locked_until        DATETIME2      NULL,
--     email_verified_at   DATETIME2      NULL,
--     mobile_verified_at  DATETIME2      NULL,
--     tier                VARCHAR(20)    NOT NULL DEFAULT 'BASIC',
--     pin_hash            NVARCHAR(100)  NULL,
--     pin_failed_attempts INT            NOT NULL DEFAULT 0,
--     pin_locked_until    DATETIME2      NULL,
--     created_at          DATETIME2      NOT NULL,
--     CONSTRAINT uq_users_email  UNIQUE (email),
--     CONSTRAINT uq_users_mobile UNIQUE (mobile)
-- );
--
-- CREATE TABLE verification_tokens (
--     id          BIGINT IDENTITY(1,1) PRIMARY KEY,
--     user_id     BIGINT        NOT NULL REFERENCES users(id),
--     type        VARCHAR(30)   NOT NULL,
--     token_hash  VARCHAR(64)   NOT NULL,
--     attempts    INT           NOT NULL DEFAULT 0,
--     expires_at  DATETIME2     NOT NULL,
--     used_at     DATETIME2     NULL,
--     created_at  DATETIME2     NOT NULL
-- );
-- CREATE INDEX ix_vt_hash ON verification_tokens(token_hash);
-- CREATE INDEX ix_vt_user_type ON verification_tokens(user_id, type, created_at);
--
-- CREATE TABLE refresh_tokens (
--     id            BIGINT IDENTITY(1,1) PRIMARY KEY,
--     user_id       BIGINT        NOT NULL REFERENCES users(id),
--     token_hash    VARCHAR(64)   NOT NULL,
--     expires_at    DATETIME2     NOT NULL,
--     revoked_at    DATETIME2     NULL,
--     replaced_by   BIGINT        NULL,
--     device_label  NVARCHAR(200) NULL,
--     ip            VARCHAR(64)   NULL,
--     created_at    DATETIME2     NOT NULL
-- );
-- CREATE UNIQUE INDEX ux_rt_hash ON refresh_tokens(token_hash);
-- CREATE INDEX ix_rt_user ON refresh_tokens(user_id);
--
-- CREATE TABLE accounts (
--     id              BIGINT IDENTITY(1,1) PRIMARY KEY,
--     user_id         BIGINT         NOT NULL REFERENCES users(id),
--     account_number  VARCHAR(10)    NOT NULL,
--     currency        CHAR(3)        NOT NULL,
--     status          VARCHAR(20)    NOT NULL,
--     balance         DECIMAL(19,4)  NOT NULL DEFAULT 0,
--     version         BIGINT         NOT NULL DEFAULT 0,
--     created_at      DATETIME2      NOT NULL,
--     CONSTRAINT uq_accounts_number UNIQUE (account_number),
--     CONSTRAINT uq_accounts_user_currency UNIQUE (user_id, currency)
-- );
--
-- CREATE TABLE audit_events (
--     id          BIGINT IDENTITY(1,1) PRIMARY KEY,
--     user_id     BIGINT         NULL,
--     event_type  VARCHAR(40)    NOT NULL,
--     ip          VARCHAR(64)    NULL,
--     user_agent  NVARCHAR(300)  NULL,
--     details     NVARCHAR(500)  NULL,
--     created_at  DATETIME2      NOT NULL
-- );
-- CREATE INDEX ix_audit_user ON audit_events(user_id, created_at);
--
-- CREATE TABLE outbox_events (
--     id            BIGINT IDENTITY(1,1) PRIMARY KEY,
--     event_type    VARCHAR(80)    NOT NULL,
--     aggregate_id  VARCHAR(40)    NOT NULL,
--     payload       NVARCHAR(MAX)  NOT NULL,
--     created_at    DATETIME2      NOT NULL,
--     published_at  DATETIME2      NULL
-- );
-- CREATE INDEX ix_outbox_unpublished ON outbox_events(published_at, id);
