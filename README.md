# Virtual Bank API (phases 1 and 3)

Spring Boot 3.3 / Java 21 / SQL Server. Phase 1 covers register, activation, login with lockout,
refresh, logout, forgot and reset password, and the virtual account created at registration.
No payment providers yet.

## Run it

```bash
docker compose up -d
docker exec -it $(docker compose ps -q sqlserver) /opt/mssql-tools18/bin/sqlcmd \
  -S localhost -U sa -P 'Vbank_Dev_Passw0rd!' -C -Q "IF DB_ID('vbank') IS NULL CREATE DATABASE vbank;"
mvn spring-boot:run
```

Flyway creates the tables on start. Activation emails and SMS messages are printed in the
application log (`ConsoleNotificationSender`); the 6-digit code and links are in there.
Swagger UI: http://localhost:8080/swagger-ui.html

Tests: `mvn test` (unit tests only; no database needed).

## Try the flow

```bash
curl -s -X POST localhost:8080/api/v1/auth/register -H 'Content-Type: application/json' \
  -d '{"fullName":"Alpha Sabawu","email":"alpha@example.com","mobile":"+263771234567","password":"Passw0rd123"}'
# copy the email token and SMS code from the log, then:
curl -s "localhost:8080/api/v1/auth/verify-email?token=<EMAIL_TOKEN>"
curl -s -X POST localhost:8080/api/v1/auth/verify-mobile -H 'Content-Type: application/json' \
  -d '{"email":"alpha@example.com","code":"<SMS_CODE>"}'
curl -s -X POST localhost:8080/api/v1/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"alpha@example.com","password":"Passw0rd123"}'
curl -s localhost:8080/api/v1/accounts/me -H "Authorization: Bearer <ACCESS_TOKEN>"
```

## Endpoints (under /api/v1)

| Method | Path | Notes |
| --- | --- | --- |
| POST | /auth/register | 201, 400, 409. Creates user and PENDING account, sends email link and SMS link + code |
| GET | /auth/verify-email?token= | Link from the email |
| GET | /auth/verify-mobile?token= | Link from the SMS |
| POST | /auth/verify-mobile | `{email, code}`; code dies after 5 wrong tries |
| POST | /auth/resend-activation | `{email, channel: EMAIL or MOBILE}`; 3 resends per hour, always 202 for unknown emails |
| POST | /auth/login | 200, 401, 403 (not activated), 423 (locked, with `retryAfterSeconds` and `Retry-After`) |
| POST | /auth/refresh | Rotates the refresh token; reuse of an old one revokes every session |
| POST | /auth/logout | Body `{refreshToken}` |
| POST | /auth/forgot-password | Always 202 |
| POST | /auth/reset-password | Clears the lock and revokes all refresh tokens |
| GET | /me, /me/security-events | Bearer token |
| GET | /accounts/me | First (registration) account: number, status, balance |
| GET | /accounts | All of the user's accounts, one per currency |
| POST | /accounts | `{currency}` opens an account in another supported currency (USD, ZWG) |
| GET | /accounts/{number} | Balance plus today's transfer limits and usage |
| GET | /accounts/{number}/transactions?page=&size= | History, newest first, with `hasMore` |
| GET | /accounts/lookup/{number} | Recipient check before sending: currency and masked name ("Alice T.") |
| PUT | /me/pin | `{password, pin}` sets or changes the 6-digit transaction PIN; also clears a PIN lock |
| POST | /transfers | `{fromAccountNumber, toAccountNumber, amount, description?, pin}`, optional `Idempotency-Key` header |
| POST | /dev/fund | `{accountNumber, amount}` test money; only with `DEV_TOOLS_ENABLED=true` |

## Rules implemented

- 3 wrong passwords lock the user for 15 minutes (`LoginAttemptPolicy`, unit tested with fixed instants).
  The attempt that triggers the lock already returns 423. The counter restarts after a lock ends,
  and a password reset clears the lock immediately.
- Account becomes ACTIVE only after both email and mobile are verified.
- Tokens, refresh tokens and SMS codes are stored hashed. Passwords use BCrypt (cost 12).
- Events (`user.registered`, `user.activated`, `password.reset.requested`, `security.event`) go to the
  `outbox_events` table through `EventPublisher`. Kafka comes in phase 4.

## Ledger and transfers (phase 3)

- Every movement is one `ledger_transactions` row plus two `ledger_entries` (signed amounts that sum to zero).
  Both tables are append-only, enforced by database triggers; corrections will be reversing transactions.
- `accounts.balance` is a cache of the entry sum, changed only by `LedgerService`. The `version` column makes a
  concurrent change fail instead of overwriting; `TransferService` retries up to 5 times from fresh balances
  and limits, so neither the balance nor the daily limit can be raced past.
- System accounts (`kind = SYSTEM`, e.g. `FUNDING`) are the bank's side of a posting and may go negative.
  All balances together always sum to zero.
- Transfers are same-currency only for now (`CURRENCY_MISMATCH` otherwise). Limits per currency are in
  `app.accounts.currencies`; the daily limit resets at midnight UTC.
- The PIN has its own 3-strike, 30-minute lock (`PinAttemptPolicy`), separate from the login lock. Wrong PIN
  returns 422 `INVALID_PIN` with `attemptsLeft` (not 401, so clients do not mistake it for an expired session).
- Error codes: `PIN_NOT_SET`, `INVALID_PIN`, `PIN_LOCKED`, `WEAK_PIN`, `INSUFFICIENT_FUNDS`, `SELF_TRANSFER`,
  `RECIPIENT_NOT_FOUND`, `RECIPIENT_INACTIVE`, `CURRENCY_MISMATCH`, `LIMIT_PER_TRANSFER`, `LIMIT_DAILY`,
  `IDEMPOTENCY_KEY_REUSED`, `CONCURRENT_UPDATE`.

The Postman collection `postman/Virtual Bank API.postman_collection.json` covers phases 1 and 3. Set the
`email`/`password` and `recipientEmail`/`recipientPassword` collection variables to two activated users, then run the
"Phase 3 - Ledger & transfers" folder in order. From the terminal:
`postman collection run "postman/Virtual Bank API.postman_collection.json" -i "Phase 3 - Ledger & transfers"`.

To try transfers locally, start with `DEV_TOOLS_ENABLED=true mvn spring-boot:run`, set a PIN, fund an account
through `/dev/fund`, then send. When querying the database with `sqlcmd`, pass `-I`: the filtered unique indexes
on `accounts` need `QUOTED_IDENTIFIER ON` for any insert or update.

## Known limits (deliberate for phase 1)

- Register returns 409 for a taken email or mobile, which reveals that it is registered. Common trade-off for sign-up UX.
- Rate limiter is in memory (one instance).
- Notifications are logged, not sent. Implement `NotificationSender` for real SMTP and an SMS gateway.
- No integration tests yet: add Testcontainers (SQL Server) next.
