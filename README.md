# Virtual Bank API

The backend for **Virtual Bank**, a multi-currency banking project: a Spring Boot 3.3 API on Java 21, with SQL Server,
Kafka and payment providers (Stripe, PayPal, EcoCash, Ziina). Customers hold accounts in nine currencies, send money,
convert between currencies and top up or withdraw.

Virtual Bank is three repositories:

| Repository | What it is |
| --- | --- |
| [virtual-bank-api](https://github.com/al-zero/virtual-bank-api) (this one) | The API. Start here; both apps need it. |
| [virtual-bank-web](https://github.com/al-zero/virtual-bank-web) | The Angular web portal |
| [virtual-bank-app](https://github.com/al-zero/virtual-bank-app) | The Flutter mobile app |

It is a personal project. Nothing here is meant to hold real money.

## Getting started

### 1. Install

| Tool | Version | Check with |
| --- | --- | --- |
| Java (JDK) | 21 | `java -version` |
| Maven | 3.9 or newer | `mvn -v` |
| Docker Desktop | any recent | `docker compose version` |

On an Apple Silicon Mac, turn on **Use Rosetta for x86_64/amd64 emulation** in Docker Desktop's settings (General).
Microsoft only publishes SQL Server for Intel, so Docker runs it through Rosetta.

### 2. Clone

Keep the three repositories side by side; the web portal's instructions assume it.

```bash
mkdir virtual-bank && cd virtual-bank
git clone https://github.com/al-zero/virtual-bank-api.git
git clone https://github.com/al-zero/virtual-bank-web.git   # optional: the web portal
git clone https://github.com/al-zero/virtual-bank-app.git   # optional: the mobile app
cd virtual-bank-api
```

### 3. Start SQL Server and Kafka, then create the database

```bash
docker compose up -d
./scripts/create-db.sh      # waits for SQL Server to start (up to a minute), then creates the vbank database
```

### 4. Run the API

```bash
DEV_TOOLS_ENABLED=true mvn spring-boot:run
```

If `java -version` shows another version, point Maven at Java 21 first. On a Mac:
`export JAVA_HOME=$(/usr/libexec/java_home -v 21)`.

The API is ready when the log says `Started VirtualBankApplication`. Flyway creates all the tables on the first start.

- Health check: http://localhost:8080/actuator/health returns `{"status":"UP"}`
- API documentation: http://localhost:8080/swagger-ui.html

`DEV_TOOLS_ENABLED=true` turns on two local-only helpers: "Add test money" (`POST /api/v1/dev/fund`) and a simulated
payment provider (`MOCK`), so everything works without any payment keys. Never use it outside your own machine.

### 5. Create your first user

Open the web portal or the mobile app (see their READMEs) and register. Any mobile number in international format
works, e.g. `+263771234567`. No real email or SMS is sent: the activation link and the 6-digit code are printed in
the API's log, between `=== EMAIL to ...` and `=== SMS to ...` lines. Paste them on the Activate screen, sign in,
set a transaction PIN in Settings, then use "Add test money" on an account.

### Tests

```bash
mvn test      # unit tests; no database or Docker needed
```

### Troubleshooting

| Problem | Fix |
| --- | --- |
| `Port 8080 was already in use` | Stop the other program, or run with `SERVER_PORT=8081` (then point the apps at 8081) |
| `Login failed for user 'sa'` or `Connection refused` on start | SQL Server is still starting; run `./scripts/create-db.sh`, which waits for it |
| `Port 1433` or `9092` already allocated | Another SQL Server or Kafka is running; stop it, or change the port in `docker-compose.yml` |
| SQL Server container keeps restarting on a Mac | Turn on Rosetta in Docker Desktop (step 1) and give Docker at least 2 GB of memory |
| `invalid target release: 21` | Maven is using an older Java; set `JAVA_HOME` as shown in step 4 |

### Payment providers (optional)

Every provider is off by default. Keys never go in `src/main/resources/application.yml`: pass them as environment
variables (`STRIPE_SECRET_KEY`, `PAYPAL_CLIENT_ID`, ...) or put them in `config/application.yml` in this folder.
Spring Boot loads that file on top of the bundled one, and Git ignores it. Each provider's setup is described below:
Stripe, PayPal, EcoCash and Ziina.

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

The full list, with request and response shapes, is in Swagger UI (http://localhost:8080/swagger-ui.html).

| Method | Path | Notes |
| --- | --- | --- |
| POST | /auth/register | 201, 400, 409. Creates the user and a PENDING account, sends an email link and an SMS code |
| GET | /auth/verify-email?token= | Link from the email |
| POST | /auth/verify-mobile | `{email, code}`; the code stops working after 5 wrong tries |
| POST | /auth/resend-activation | `{email, channel: EMAIL or MOBILE}`; 3 resends per hour |
| POST | /auth/login | 200, 401, 403 (not activated), 423 (locked, with `retryAfterSeconds`) |
| POST | /auth/refresh, /auth/logout | Rotates the refresh token; reusing an old one signs out every session |
| POST | /auth/forgot-password, /auth/reset-password | Always 202 for the first; the second clears a lock |
| GET | /me, /me/security-events | Profile and security activity |
| PUT | /me/pin | `{password, pin}` sets or changes the 6-digit transaction PIN |
| GET, POST | /accounts | List accounts, or open one in another currency with `{currency}` |
| GET | /accounts/{number}, /accounts/{number}/transactions | Balance with today's limits; paged history |
| GET | /accounts/lookup/{number} | Recipient check before sending: currency and masked name |
| POST | /transfers | Send money (same currency, PIN, optional `Idempotency-Key`) |
| GET | /fx/rates · POST /fx/quotes, /fx/conversions | Convert between your own currencies |
| GET | /rails | The payment providers switched on, with their currencies |
| POST, GET | /topups, /topups/{id}, /topups/{id}/capture | Add money from a provider |
| POST | /withdrawals, /withdrawals/{id}/refresh | Send money out to a provider |
| POST | /moves, /moves/{id}/refresh | PayPal to EcoCash (or back) in one step |
| POST | /webhooks/{rail} | Provider callbacks; the signature is checked first |
| POST | /dev/fund | Test money; only with `DEV_TOOLS_ENABLED=true` |

## Rules implemented

- 3 wrong passwords lock the user for 15 minutes (`LoginAttemptPolicy`, unit tested with fixed instants).
  The attempt that triggers the lock already returns 423. The counter restarts after a lock ends,
  and a password reset clears the lock immediately.
- Account becomes ACTIVE only after both email and mobile are verified.
- Tokens, refresh tokens and SMS codes are stored hashed. Passwords use BCrypt (cost 12).
- Events (`user.registered`, `user.activated`, `password.reset.requested`, `security.event`) go to the
  `outbox_events` table through `EventPublisher`, in the same transaction as the change. See Kafka below.

## Ledger and transfers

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

The Postman collection `postman/Virtual Bank API.postman_collection.json` covers sign-up and transfers. Set the
`email`/`password` and `recipientEmail`/`recipientPassword` collection variables to two activated users, then run the
"Phase 3 - Ledger & transfers" folder in order. From the terminal:
`postman collection run "postman/Virtual Bank API.postman_collection.json" -i "Phase 3 - Ledger & transfers"`.

To try transfers locally, start with `DEV_TOOLS_ENABLED=true mvn spring-boot:run`, set a PIN, fund an account
through `/dev/fund`, then send. When querying the database with `sqlcmd`, pass `-I`: the filtered unique indexes
on `accounts` need `QUOTED_IDENTIFIER ON` for any insert or update.

## Top-ups through payment rails

Money from outside always lands in the virtual account first; rails never pay each other directly.

- `PaymentRailAdapter` is the only thing that talks to a provider. Each rail declares `canPayIn`, `canPayOut`
  and its currencies; `GET /api/v1/rails` lists the rails switched on, so clients offer only working ones.
- A top-up is a `rail_transfers` row: CREATED when the provider order exists, COMPLETED only once the provider
  captured the money **and** the ledger posted it (`PAYIN`, from the rail's system account, e.g. `PAYPAL`).
  FAILED and CANCELLED move nothing. A capture for a different amount than requested is never credited.
- Flow: `POST /topups` (optional `Idempotency-Key`) returns `approvalUrl` → the user approves at the provider
  → the provider redirects to `/topups/return/{rail}`, which captures and shows a small "Money added" page →
  the app reads `GET /topups/{id}` (or calls `POST /topups/{id}/capture`).
- Webhooks: `POST /api/v1/webhooks/{rail}`. The signature is checked with the provider before anything happens;
  each event id is stored once in `provider_events`, so redeliveries do nothing. A completed-capture webhook
  finishes a top-up even if the user never came back to the app. Return page, app and webhook can race safely:
  whichever arrives first credits, the rest see COMPLETED.
- Provider calls never run inside a database transaction.
- `MOCK` rail (only with `DEV_TOOLS_ENABLED=true`): a simulated provider; opening its approval URL completes
  the top-up. Lets the whole flow run locally without keys. It is labelled `simulated` in `/rails`.

### Withdrawals (payouts)

`POST /api/v1/withdrawals` (`accountNumber`, `amount`, `rail`, `destination`, `pin`, optional `Idempotency-Key`).
Money is never sent before it is held:

1. **PAYOUT**: customer → `PAYOUT_HOLD` system account, together with a CREATED `rail_transfers` row (direction OUT).
2. The rail is asked to pay, outside any transaction, with the row's id as the provider's idempotency key.
3. **PAYOUT_SENT** (hold → the rail's account) when the rail confirms, or **PAYOUT_RETURNED** (hold → customer)
   when it says it never will. An unclear answer (timeout, 5xx) changes nothing: the money stays held and
   `POST /withdrawals/{id}/refresh`, a payout webhook or the one-minute sweep asks again with the same id.

- **PayPal** pays to a PayPal email (Payouts API). `UNCLAIMED` (the email has no PayPal account yet) stays
  processing; PayPal returns it after 30 days and the customer is refunded automatically.
- **Simulated payout** (`app.rails.simulated-payout`): for rails without a payout API (EcoCash, Square, ...).
  Clearly labelled; the ledger moves the money out like a real payout but nothing reaches the destination.
- Withdrawals share the daily limit with transfers; a returned withdrawal no longer counts.
- Events: `payout.completed`, `payout.failed`. Webhooks: add `PAYMENT.PAYOUTS-ITEM.*` to the PayPal webhook.

### EcoCash (USD and ZWG)

- **Top-up** (Online Payments): the app sends the customer's EcoCash number; EcoCash asks them for their PIN on
  their phone. There is no web page: the app shows "Approve on your phone" and checks with EcoCash's lookup. In the
  sandbox the PIN is simulated and the outcome is chosen by `merchant-pin` (0000 succeeds, 1111 insufficient
  funds, 2222 wrong PIN, 9999 over limit).
- **Withdrawal** (Merchant to Subscriber): pays an EcoCash number. EcoCash documents no idempotency key, so the
  adapter looks a payout up (EXTERNALTRANSACTIONLOOKUP) before sending it; a retry can never pay twice.
- **Notifications**: EcoCash posts to `/api/v1/webhooks/ecocash`, but the format and signing are undocumented, so
  a notification only triggers our own lookup; its content is never trusted.

Setup (developers.ecocash.co.zw, free sandbox):
1. Register, then under **Sandbox → Instant Payments** copy the username and password, and note the merchant code
   and number. Set `ECOCASH_ENABLED=true`, `ECOCASH_PAYMENTS_USERNAME`, `ECOCASH_PAYMENTS_PASSWORD`,
   `ECOCASH_MERCHANT_CODE`, `ECOCASH_MERCHANT_NUMBER`.
2. Under **Test Numbers**, whitelist (and OTP-verify) the numbers you will pay from and to.
3. For withdrawals, under **Your Credentials** copy the client id/secret and the channel API user, and generate the
   encrypted password in the **API Console**: `ECOCASH_CLIENT_ID`, `ECOCASH_CLIENT_SECRET`, `ECOCASH_API_USERNAME`,
   `ECOCASH_API_PASSWORD_ENCRYPTED`. Without these EcoCash offers top-ups only.

### PayPal sandbox setup

1. Sign in at developer.paypal.com → Apps & Credentials → **Sandbox** → Create App (type Merchant).
   Copy the Client ID and Secret.
2. Under Testing Tools → Sandbox Accounts there is a personal (buyer) test account; use it to approve payments.
3. Webhooks need a public HTTPS URL. Expose the API (e.g. `ngrok http 8080`), set `PUBLIC_BASE_URL` to it, and
   on the same app add a webhook to `<PUBLIC_BASE_URL>/api/v1/webhooks/paypal` with the events
   `CHECKOUT.ORDER.APPROVED`, `PAYMENT.CAPTURE.COMPLETED`, `PAYMENT.CAPTURE.DENIED` and all
   `PAYMENT.PAYOUTS-ITEM.*` events. Copy its Webhook ID.
4. Start the API with:
   ```bash
   PAYPAL_ENABLED=true PAYPAL_CLIENT_ID=... PAYPAL_CLIENT_SECRET=... PAYPAL_WEBHOOK_ID=... \
   PUBLIC_BASE_URL=https://<your-tunnel> mvn spring-boot:run
   ```
   Without the tunnel, top-ups still work through the return page; only webhooks need it.

PayPal does not support ZWG, so PayPal top-ups are USD only (`app.rails.paypal.currencies`). Top-ups are capped
at the currency's per-transfer limit.

## Kafka

`docker compose up -d` also starts a single-node Kafka on `localhost:9092`. Start the API with `KAFKA_ENABLED=true`.
Without it nothing changes: events simply wait in `outbox_events`, and are sent in order once it is switched on.

- **Relay** (`OutboxRelay`): every second, unpublished rows go to Kafka oldest first. The topic is the event type,
  the key the aggregate id (one user's or transfer's events stay in order), and headers carry `event-id` (the row
  id) and `event-type`. A row is marked `published_at` only after the broker acknowledges it; a failed send stops
  the pass, so a later event never overtakes an earlier one. Delivery is at least once.
- **Consumer** (`TransactionNotificationConsumer`, group `transaction-notifications`): debit and credit emails for
  `transfer.completed`, `payin.completed`, `payout.completed` and `payout.failed`. It records each event id in
  `processed_events` in the same transaction, so a redelivery is skipped.
- **Failures**: retried with backoff (1, 2, 4, 8 s), then sent to `<topic>.DLT` so the partition moves on. A bad
  payload or missing `event-id` goes to the DLT at once. Topics and DLTs are created on start (`app.kafka.topics`).
- Kafka never moves money: by the time an event exists, the ledger has committed it.
- One relay per database; with several API instances, enable it on one (or add row locking).

Inspect a topic: `docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic transfer.completed --from-beginning --property print.headers=true`

### Gulf top-ups: Ziina

Users can open an **AED** account (`POST /api/v1/accounts` with `{"currency":"AED"}`) and top it up through Ziina (UAE):

- `ZiinaAdapter` uses the Payment Intent API (`https://api-v2.ziina.com/api`). The customer pays on Ziina's hosted
  page and comes back to `/topups/return/ZIINA?token=<intent id>`. Ziina has no capture step: the return page, the
  app and the webhook all read the intent and credit it once its status is `completed`. Amounts go in fils (minor
  units), and the minimum is 2 AED (`TOPUP_MINIMUM`).
- Webhook: register `<public-base-url>/api/v1/webhooks/ZIINA` with a secret (`POST /webhook` at Ziina, one URL
  per account). Ziina signs the body as hex HMAC-SHA256 in `X-Hmac-Signature`. Only `payment_intent.status.updated`
  is acted on.
- **Top-up only.** Ziina's Transfer API pays other Ziina users, not banks or wallets, and has no test mode.
  Withdrawals from AED use the labelled simulated payout; convert AED to USD to use the USD rails.
- Ziina has no separate sandbox host. `ZIINA_TEST=true` (the default) creates test payments, where any card works
  and nothing is charged.

```bash
ZIINA_ENABLED=true ZIINA_API_KEY=... ZIINA_WEBHOOK_SECRET=... mvn spring-boot:run
```

Without keys, `DEV_TOOLS_ENABLED=true` lets the MOCK rail top up AED accounts too.

### Card top-ups: Stripe

- `StripeAdapter` opens a Stripe Checkout page for GBP, JPY and ZAR (`STRIPE_CURRENCIES`; add SAR or CNY if your
  Stripe account's country accepts them). The return page, the app and the webhook all read the Checkout session and
  credit it only when Stripe says it is `complete` **and** `paid`. Top-up only.
- Yen is sent whole (JPY 1500 is `1500`), the others in minor units (GBP 10.50 is `1050`).
- Only test keys are accepted. A live key stops the API from starting unless `STRIPE_ALLOW_LIVE=true`.
- Webhook: `<public-base-url>/api/v1/webhooks/STRIPE` with `checkout.session.completed`,
  `checkout.session.async_payment_succeeded`, `checkout.session.async_payment_failed` and `checkout.session.expired`.
  Locally: `stripe listen --forward-to localhost:8080/api/v1/webhooks/STRIPE`, which prints the `whsec_...` secret.

```bash
STRIPE_ENABLED=true STRIPE_SECRET_KEY=sk_test_... STRIPE_WEBHOOK_SECRET=whsec_... mvn spring-boot:run
```

Pay with card 4242 4242 4242 4242, any future expiry and any CVC.

### Currencies

USD, ZWG, AED, ZAR, GBP, SAR, CNY, JPY and RUB, set with their limits in `app.accounts.currencies`. Yen has no decimals
(`Currencies`). SAR, CNY and RUB have no real rail: they are filled by the MOCK rail or a conversion, and their
withdrawals are simulated. RUB is meant to stay that way (sanctions, card-network suspensions).

### Currency conversion

Customers convert between their own accounts at the international mid-market rate, with no fee by default:

1. `POST /api/v1/fx/quotes` with `fromAccountNumber`, `toAccountNumber` and `amount` fixes the rate for 60 seconds
   (`app.fx.quote-seconds`). Nothing moves yet.
2. `POST /api/v1/fx/conversions` with `quoteId` and `pin` converts. Sending the same quote again returns the same
   conversion, so a retry never converts twice. An expired quote returns `FX_QUOTE_EXPIRED`.

`GET /api/v1/fx/rates?from=AED&to=USD` shows today's rate.

- **Ledger:** a conversion is two `FX` postings, one per currency: customer AED → the bank's `FX` AED account, then
  the `FX` USD account → customer USD. Each currency still sums to zero on its own. The amount received is rounded
  down to the cent.
- **Rates:** from open.er-api.com (free, no key, updated daily, cached for an hour). If the feed is down, AED uses
  its official peg of 3.6725 per USD and the quote says `rateSource: PEG`. Attribution: rates by exchangerate-api.com.
- **Config:** `app.fx.currencies` (all currencies except ZWG; ZWG is left out because there is no reliable public
  mid-market rate). `FX_SPREAD_PERCENT` takes a margin off the rate (0 by default).
- Conversions do not count towards the daily transfer limit, since no money leaves the bank, but each one is capped
  at the source currency's per-transfer limit.

### Moving money between rails (PayPal ⇄ EcoCash)

`POST /api/v1/moves` moves money from one rail to another in one step, through the customer's account:

```json
{ "accountNumber": "7453121381", "amount": 5.00, "fromRail": "PAYPAL", "toRail": "ECOCASH",
  "destination": "0771234567", "pin": "123456", "client": "WEB" }
```

(`payer` is also needed when the source is a phone rail such as EcoCash.) The PIN is checked once, and the
onward leg (destination, limits, payout rail) is checked **before** anything moves. Then:

1. A top-up from `fromRail` (approve at `approvalUrl`, or on the phone). Nothing goes out before it arrives.
2. Once it is credited, the bank starts a withdrawal to `toRail` by itself (keyed `move-<id>`, so it starts once
   however many paths report the arrival; a sweep picks up any that were interrupted).
3. If the onward leg cannot start, or the destination refuses it, the money stays in (or comes back to) the account.

Status: `PAYING_IN` → `SENDING` → `COMPLETED`, or `KEPT` (in the account; `note` says why) or `FAILED` (nothing
taken). Poll `POST /api/v1/moves/{id}/refresh`. After a PayPal approval the browser comes back to the portal's
`/move?move=<id>` or the app's `vbank://app/move/<id>`. Both legs appear in the account history.

## Known limits

- Register returns 409 for a taken email or mobile, which reveals that it is registered. Common trade-off for sign-up UX.
- Rate limiter is in memory (one instance).
- Notifications are logged, not sent. Implement `NotificationSender` for real SMTP and an SMS gateway.
- No automated integration tests against a real database yet (Testcontainers would be the next step).
