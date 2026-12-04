# Payment Gateway

A Java 25 / Spring Boot JSON HTTP API that authorizes payments against a simulated bank, storing data in a SQLite file. See `docs/specs/payment-authorization.md` and `docs/plans/payment-authorization/plan.md`.

## Run

```
./gradlew bootRun
```

or build and run the jar:

```
./gradlew build
java -jar build/libs/payment-gateway-0.0.1-SNAPSHOT.jar
```

On Windows PowerShell, use `.\gradlew.bat` instead of `./gradlew`.

The database file path is `gateway.db.path` (default `data/payment-gateway.db`); its folder is created at startup. Override it, for example: `java -jar build/libs/payment-gateway-0.0.1-SNAPSHOT.jar --gateway.db.path=/tmp/gateway.db`.

## Tests

| Command | What it runs |
|---|---|
| `./gradlew test` | Unit tests (`src/test/java/com/example/gateway/unit`), without Spring |
| `./gradlew integrationTest` | Integration tests (`src/test/java/com/example/gateway/integration`): full application on a SQLite file in a temporary folder |
| `./gradlew build` | Compiles with `-Xlint:all -Werror`, checks formatting (`spotlessCheck`) and style (`checkstyleMain`, `checkstyleTest`), runs both suites and builds the jar |
| `./gradlew spotlessApply` | Rewrites the Java files in place to the project format |
| `./gradlew spotlessCheck` | Reports unformatted Java files without changing them |
| `./gradlew checkstyleMain checkstyleTest` | Runs Checkstyle on the main and test sources; reports go to `build/reports/checkstyle/` |

## Code style

Java files under `src/main/java` and `src/test/java` are formatted by [Palantir Java Format](https://github.com/palantir/palantir-java-format) through Spotless (ADR-0006): 4-space indentation, 120 columns, sorted imports, no unused imports. `./gradlew build` fails when a file is not formatted, naming the file and showing the diff.

- `./gradlew spotlessApply` fixes every file in place; `./gradlew spotlessCheck` only reports.
- Working copies use LF line endings (`.gitattributes`; `*.bat` keeps CRLF). After pulling this change, refresh the working copy once if files still show CRLF: commit or stash your work, then `git rm --cached -r . && git reset --hard`, or run `./gradlew spotlessApply`.
- IntelliJ IDEA: install the `palantir-java-format` plugin and enable it in Settings > Tools > palantir-java-format Settings.
- Claude Code formats each `.java` file it writes or edits: a shared `PostToolUse` hook in `.claude/settings.json` runs `.claude/hooks/format-java.sh`, which calls `./gradlew spotlessApply -PspotlessIdeHook=<file>` for that file only. It needs a Bash on the PATH (Git Bash on Windows).
- To hide the formatting commit from `git blame`, run once: `git config blame.ignoreRevsFile .git-blame-ignore-revs`. GitHub applies the file on its own.

### Checkstyle

[Checkstyle](https://checkstyle.org) enforces the rules a formatter can't (no star or unused imports, naming, braces, no empty blocks, and similar), configured in `config/checkstyle/checkstyle.xml`. It has no layout checks, so it never contradicts Spotless. `./gradlew build` fails on any violation; run `./gradlew checkstyleMain checkstyleTest` to check on its own.

- Reports are written to `build/reports/checkstyle/` (`main.html`, `test.html`); the console output names the file and line.
- To suppress a one-off finding, annotate the code: `@SuppressWarnings("checkstyle:AvoidStarImport")` (use the check's name). Prefer fixing the code.
- IntelliJ IDEA: install the Checkstyle-IDEA plugin and point it at `config/checkstyle/checkstyle.xml`.

## API

### Submit a payment: `POST /payments`

Headers: `X-Merchant-Id` (required; a missing or blank value returns `400 {"error": "missing_merchant_id"}`), `Idempotency-Key` (required, see Request keys) and `Content-Type: application/json`.

```json
{"cardNumber": "4242424242424240", "expiryMonth": 12, "expiryYear": 2030, "cvv": "123", "amount": 5000, "currency": "USD"}
```

`amount` is a whole number in the currency's smallest unit (5000 = USD 50.00). The payment is sent to the simulated bank, recorded, and returned with `201`:

```json
{"id": "58b7b4ef-3303-4dc2-94be-6a8873c481c3", "status": "authorized", "amount": 5000, "currency": "USD",
 "card": {"last4": "4240", "expiryMonth": 12, "expiryYear": 2030}}
```

`status` is `authorized`, `declined`, `pending` or `unresolved` (see Pending payments and Unresolved payments). `GET /payments/{id}` can also return `in_progress` while the first bank call is still running. A new payment returns `201`, or `202` if it is pending. Only the last four digits of the card and its expiry are ever returned; the full card number and CVV never are.

#### Request keys

`Idempotency-Key` is a key you choose for each payment: 1 to 255 characters. A missing, empty or too-long key is a `422` listed together with the other validation failures (field `Idempotency-Key`). Keys are per merchant: two merchants can use the same key for two separate payments, and keys are kept for as long as the payments are.

The payment is recorded as `in_progress` before the bank is called, so a key is used at most once. Sending the same key again returns:

| Situation | Response |
|---|---|
| Same card number, expiry, amount and currency (the CVV isn't compared) | `200` with the existing payment; the bank isn't contacted again |
| Different card number, expiry, amount or currency | `409 {"error": "key_reused"}`; the existing payment is unchanged |
| The original request is still being processed | `409 {"error": "in_progress"}` |

A repeat of a pending payment returns `200` with the same payment and `status` `pending`; it doesn't contact the bank.

The key is matched through a fingerprint, an HMAC-SHA256 of the card number, expiry, amount and currency keyed by `gateway.fingerprint-secret`, so the fingerprint, not the card number, is what matches keys. The full card number and CVV are stored only until the payment is final (a definite answer or `unresolved`), then cleared, leaving the last four digits. The default secret is for local runs only; set your own elsewhere, for example `--gateway.fingerprint-secret=...`.

The schema is applied with `CREATE TABLE IF NOT EXISTS` and has no migrations, so a database file created before request keys or pending payments existed lacks the new `payments` columns (`request_key`, `fingerprint`, `card_number`, `cvv`, `retries`, `next_attempt_at`): delete `data/` once.

#### Pending payments

If the bank may have processed a payment but no answer came back (the outcome is unknown), the payment is recorded as `pending` and returned with `202`. An unexpected error from the bank is treated the same way, as an unknown outcome. It is never reported as declined: a payment is `declined` only when the bank declined it.

The gateway re-sends each pending payment to the bank as the same request (same payment ID, so the bank never charges twice) until the bank gives a definite answer, then sets `authorized` or `declined`. Retrieve the payment to see the result. A job runs the retries every `gateway.retry.interval` (default `5s`; for example `--gateway.retry.interval=30s`), and each automatic retry is counted. This state is kept in the database, so retries continue after a restart: a payment a stopped gateway left mid-request (`in_progress`) is treated as pending when the gateway starts, and every pending payment is retried right away rather than waiting out its interval. If the bank's answer can't be stored, the payment stays pending and the next retry, which doesn't count against the limit, sends it again.

The full card number and CVV are needed for a retry, so they stay in the database while a payment is `in_progress` or `pending` and are discarded as soon as the payment gets a definite answer, leaving only the last four digits. The same goes for a payment that becomes `unresolved`.

#### Unresolved payments

The gateway stops after 10 automatic retries: the original attempt plus 10 retries is 11 requests to the bank in all. If the 10th retry also gets no definite answer, the payment becomes `unresolved`, a final status. It is never reported as `declined`, because the bank never declined it, and no further retries are sent. Its full card number and CVV are discarded, leaving the last four digits. A repeat with the same key returns `200` with the same payment and `status` `unresolved`, and doesn't contact the bank. Settling an unresolved payment with the bank happens outside the gateway.

#### Bank unavailable

If the bank can't be reached (the request never arrived, nothing was charged), the payment is deleted and the gateway returns `503 {"error": "bank_unavailable"}`. This is a failure you can retry, not a decline, and the key isn't used up: send the same request with the same key again and it reaches the bank and is charged once.

#### Validation

A payment is valid only if all of these hold:

- `cardNumber`: present, digits only, 14 to 19 digits.
- `expiryMonth` 1 to 12 and `expiryYear` present; the card is valid through the last day of its expiry month, judged in UTC (a card expiring 11/2026 is accepted on 2026-11-23, one expiring 10/2026 is not).
- `cvv`: 3 or 4 digits (a string).
- `amount`: a positive whole number (no fractions).
- `currency`: `USD`, `EUR` or `GBP`.

An invalid payment is not sent to the bank and not recorded. Every failure is reported together with `422`:

```json
{"errors": [{"field": "expiry", "message": "must not be in the past"}, {"field": "currency", "message": "must be one of USD, EUR, GBP"}]}
```

Missing fields are reported as `is required`. Malformed JSON or a wrongly typed value (for example a string `amount`) returns a single error with `field` `body`.

### Retrieve a payment: `GET /payments/{id}`

Header: `X-Merchant-Id` (required, as above). Returns `200` with the payment JSON shown above: its current `status`, amount, currency and the card's last four digits and expiry. The full card number and CVV are never returned.

`404 {"error": "not_found"}` is returned for an unknown ID, a malformed ID, or a payment that belongs to another merchant.

### Simulated bank

The bank runs inside the gateway and picks its answer from the card number's last digit:

| Last digit | Outcome |
|---|---|
| 1 | Declined |
| 2 | Unavailable the first time the bank sees that card number (remembered in memory, so it fails once more after a restart), then authorized |
| 3 | Charges the card, but the reply is lost the first time (the payment becomes pending); the retry gets "authorized" and the card is charged once |
| 4 | Never receives the first attempt (no charge, no reply, so the payment becomes pending; remembered in the database, so a restart doesn't repeat it); the retry is authorized |
| 5 | Never answers, on every attempt (no charge, no reply): the payment becomes pending, and after 10 automatic retries it is `unresolved` |
| 6 | Authorized after a delay (`bank.slow-delay`, default `2s`), to test a repeat that arrives while the original is processing |
| any other | Authorized |

## End-to-end tests

`postman/` holds a Postman collection (`payment-gateway.postman_collection.json`) with the folders `Payments`, `Request keys` and `Pending payments` (which also covers unresolved payments, and waits over a minute for the retries), which check `POST /payments` and `GET /payments/{id}` against a running gateway, plus two environments (`local` and `staging`). It is not part of the Gradle test commands.

1. Start the gateway (see Run) and import the collection and both environment files into Postman.
2. Select an environment and set its `baseUrl`, for example `http://localhost:8080`.
3. Run the collection with the Collection Runner, in order. Every `pm.test` names the acceptance criterion it checks.

The `Pending payments` folder waits 12 seconds for a single automatic retry and 75 seconds for the 10 retries. The waits are 2 x interval plus a margin, so keep `gateway.retry.interval` at its default 5 seconds or shorter. No API deletes payments, so each run generates its own merchant IDs and never sees another run's data. The collection needs no secrets yet.
