# Virtual Bank API (phase 1)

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
| GET | /accounts/me | Account number, status, balance |

## Rules implemented

- 3 wrong passwords lock the user for 15 minutes (`LoginAttemptPolicy`, unit tested with fixed instants).
  The attempt that triggers the lock already returns 423. The counter restarts after a lock ends,
  and a password reset clears the lock immediately.
- Account becomes ACTIVE only after both email and mobile are verified.
- Tokens, refresh tokens and SMS codes are stored hashed. Passwords use BCrypt (cost 12).
- Events (`user.registered`, `user.activated`, `password.reset.requested`, `security.event`) go to the
  `outbox_events` table through `EventPublisher`. Kafka comes in phase 4.

## Known limits (deliberate for phase 1)

- Register returns 409 for a taken email or mobile, which reveals that it is registered. Common trade-off for sign-up UX.
- Rate limiter is in memory (one instance).
- Notifications are logged, not sent. Implement `NotificationSender` for real SMTP and an SMS gateway.
- No integration tests yet: add Testcontainers (SQL Server) next.
