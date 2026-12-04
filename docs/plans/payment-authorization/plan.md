# Plan: payment-authorization

Approved: 2026-12-04 at commit `3d0a260e8d606a8b77f1b0edc4da43fe10aabfd8`
Sources: `docs/specs/payment-authorization.md`
Postman: `postman/payment-gateway.postman_collection.json`

## Goal
**Goal:** Deliver the spec's phase 1 (submit, retrieve, validate: FR-001 to FR-004) and then phase 2 (duplicates, unavailable bank, pending, automatic retries, unresolved: FR-005 to FR-011), with the additions below. The gateway is a Java/Spring Boot JSON HTTP API with a SQLite file and an in-process simulated bank, and charges each payment at most once.
**Out of scope:** Everything the spec lists as out of scope (real money or card data; refunds, transaction history, daily summaries; capture, settlement, voids, chargebacks; merchant sign-up and credentials; other currencies and conversion; settling unresolved payments). No task covers Q-001 (response time, throughput and availability targets), which stays open. CI pipelines and containers.

## Test commands
All are created by S01. Run them from the repository root; in PowerShell use `.\gradlew.bat` instead of `./gradlew`.
- Unit: `./gradlew test` (created by S01): JUnit 5 tests in `src/test/java/com/example/gateway/unit`, without Spring.
- Integration: `./gradlew integrationTest` (created by S01): `src/test/java/com/example/gateway/integration`, full application through MockMvc against a SQLite file in `@TempDir` (ADR-0001).
- Build / lint: `./gradlew build` (created by S01): compiles with `-Xlint:all -Werror`, runs both suites and builds the jar.

## Requirements
Spec items are linked by ID from `docs/specs/payment-authorization.md`. These items are added by this plan, approved by the engineer on 2026-11-23; BR-015, AC-020 and AC-021 were approved on 2026-12-04 to close audit findings, and BR-016, AC-022 and AC-023 later the same day to close the next audit's findings.

| ID | Requirement, or Given / When / Then | Basis |
|---|---|---|
| FR-012 | Pending payments keep being retried after a gateway restart, within the same 10-retry limit. A payment left mid-request by a crash is treated as pending. | ASSUMPTION |
| FR-013 | Payment requests must carry a request key: non-empty, at most 255 characters. A missing, empty or too-long key is reported together with the other validation failures. | ASSUMPTION |
| BR-012 | A card is valid through the last day of its expiry month, judged in UTC. | ASSUMPTION |
| BR-013 | The full card number is discarded at the same moment as the CVV, keeping only the last four digits. | ASSUMPTION |
| BR-014 | "Same details" for a repeated key (FR-005, FR-006) means the same card number, expiry, amount and currency. The CVV isn't compared. | ASSUMPTION |
| BR-015 | An exception from the bank call that is neither a definite answer nor "unavailable" is an unknown outcome: at submit the payment becomes pending, and in the retry job it counts as a failed retry for that payment only. | ASSUMPTION |
| BR-016 | If storing the bank's definite answer to an automatic retry fails, the payment stays pending and the failure doesn't count as a retry. The next poll sends the same request again, and the bank's repeat recognition keeps it charged at most once. | ASSUMPTION |
| NFR-003 | Automatic retries run at a fixed, configurable interval, 5 seconds by default (answers spec Q-002). | ASSUMPTION |
| AC-015 | FR-012: Given a pending payment, or one left in progress by a crash, when the gateway starts on that database, then automatic retries continue within the limit and the payment reaches the bank's result, charged once. | ASSUMPTION |
| AC-016 | FR-013: Given a payment request with no request key and a 2-digit CVV, when it is submitted, then both failures are reported and nothing is sent to the bank. | ASSUMPTION |
| AC-017 | BR-012: Given today is 2026-11-23 (UTC), when payments are submitted, then one expiring 11/2026 is accepted and one expiring 10/2026 is rejected. | ASSUMPTION |
| AC-018 | BR-006, BR-013: Given a payment that got a definite answer or became unresolved, when its stored record is read, then it holds no full card number and no CVV, only the last four digits. | ASSUMPTION |
| AC-019 | BR-014: Given an authorized payment submitted with key K, when the same details are submitted again with key K but a different CVV, then the original payment is returned and the bank isn't contacted. | ASSUMPTION |
| AC-020 | BR-015, BR-002: Given a bank that throws an unexpected error for card X, when X is submitted, then the response is 202 `pending`, never 500 or `declined`; while X keeps failing, a pending card ending in 4 submitted after it still becomes `authorized`, and X becomes `unresolved` after 10 automatic retries (11 bank calls) with its card data cleared. | ASSUMPTION |
| AC-021 | BR-001, FR-012: Given a payment that is `in_progress` while its first bank call runs, when the retry job polls, then that payment isn't sent to the bank. | ASSUMPTION |
| AC-022 | BR-016, BR-015: Given a pending payment whose definite answer can't be stored, when the retry job polls, then it stays `pending` with its retry count unchanged and other pending payments still complete; once storing works again, it reaches the bank's result, charged once. | ASSUMPTION |
| AC-023 | FR-012, BR-001: Given a database with a payment left `in_progress`, when the gateway starts, then the payment is `pending` and due before the retry job is scheduled. | ASSUMPTION |

## Decisions
- [ADR-0001: Java, Spring Boot and the Gradle wrapper, with separate unit and integration suites](../../adr/0001-java-spring-boot-gradle.md), new
- [ADR-0002: SQLite through JdbcClient with one connection](../../adr/0002-sqlite-jdbc-single-connection.md), new
- [ADR-0003: JSON HTTP API with merchant and request-key headers](../../adr/0003-http-api.md), new
- [ADR-0004: In-process simulated bank driven by the card number](../../adr/0004-in-process-simulated-bank.md), new
- [ADR-0005: Record before calling the bank, and retry pending payments from the database](../../adr/0005-payment-lifecycle-and-retries.md), new

## Tasks
### S01: Project setup
- **Status:** `DONE`
- **Covers:** none (setup task; creates the test commands)
- **Depends on:** none
- **Branch:** `build/payment-authorization-s01-project-setup`
- **Scope:** Per ADR-0001 and ADR-0002: `settings.gradle.kts`, `build.gradle.kts` (Spring Boot web and JDBC starters, `sqlite-jdbc`, JVM Test Suite `integrationTest` wired into `check`, `-Xlint:all -Werror`, Awaitility in the integration suite), Gradle wrapper files (`gradlew`, `gradlew.bat`, `gradle/wrapper/*`) taken from a Spring Initializr project (Gradle, Kotlin DSL) because Gradle isn't installed; application class; SQLite datasource from `gateway.db.path` (default `data/payment-gateway.db`, parent folder created at startup) with a one-connection pool; an empty `schema.sql` applied at startup; one sample unit test and one integration test that the application context starts on a `@TempDir` database; `.gitignore` for `build/`, `.gradle/`, `data/`. Docs: create `README.md` with how to run the gateway and the three test commands.
- **Extra checks:** `./gradlew --version` runs from the wrapper; `java -jar build/libs/<jar>` starts and creates the database file.
- **Commit:** `build: set up Spring Boot project with SQLite and test suites`

### S02: Submit a payment
- **Status:** `DONE`
- **Covers:** FR-001, FR-002, BR-002, BR-005, BR-007, NFR-001, NFR-002; the submit half of AC-001, AC-002, AC-012
- **Depends on:** S01
- **Branch:** `feat/payment-authorization-s02-submit-payment`
- **Scope:** `POST /payments` per ADR-0003 with required `X-Merchant-Id` (400 if missing), body `cardNumber`, `expiryMonth`, `expiryYear`, `cvv`, `amount`, `currency`. `Bank` interface and simulated bank per ADR-0004 with only digit 1 (declined) and the default (authorized) for now, its request/charge table, and repeat recognition by payment ID. `payments` table: UUID ID, merchant ID, last four digits, expiry, amount, currency, status, created time; no full card number or CVV is stored. Call the bank, then record the payment and return 201 with the payment JSON. One `@RestControllerAdvice` for error bodies. No validation yet (S04) and no request keys yet (S05). Docs: README API section (endpoint, headers, request and response, bank digits 1 and default).
- **Extra checks:** curl smoke test against the running jar: one authorized and one declined payment.
- **Commit:** `feat: submit payments to the simulated bank`

### S03: Retrieve a payment
- **Status:** `DONE`
- **Covers:** FR-003, BR-003, BR-004, BR-005; AC-001, AC-002, AC-012, AC-013
- **Depends on:** S02
- **Branch:** `feat/payment-authorization-s03-retrieve-payment`
- **Scope:** `GET /payments/{id}` per ADR-0003 with required `X-Merchant-Id`: 200 with the payment JSON (card limited to last four digits and expiry); 404 `not_found` for an unknown ID, a malformed ID, or another merchant's payment. Integration tests assert that no submit or retrieve response contains the full card number or CVV. Docs: README API section for retrieval.
- **Extra checks:** none
- **Commit:** `feat: retrieve a payment by ID`

### S04: Reject invalid payments
- **Status:** `DONE`
- **Covers:** FR-004, BR-008, BR-011 (invalid part), BR-012; AC-003, AC-017
- **Depends on:** S02
- **Branch:** `feat/payment-authorization-s04-reject-invalid`
- **Scope:** Validate `POST /payments` per BR-008 and BR-012 and report every failure together as 422 `{"errors": [{"field", "message"}]}`, including missing fields and malformed JSON. A UTC `Clock` bean decides today's date; integration tests replace it to fix today at 2026-11-23. Invalid payments aren't sent to the bank and aren't recorded. Docs: README validation rules and 422 format.
- **Extra checks:** none
- **Commit:** `feat: reject invalid payments`

### S05: Request keys and repeated payments
- **Status:** `DONE`
- **Covers:** FR-005, FR-006, FR-007, FR-013, BR-001, BR-009, BR-010, BR-014; AC-004, AC-005, AC-006, AC-014, AC-016, AC-019
- **Depends on:** S03, S04, S09
- **Branch:** `feat/payment-authorization-s05-request-keys`
- **Scope:** Per ADR-0003 and ADR-0005: required `Idempotency-Key` header, validated with the body fields (FR-013). Add `request_key` and `fingerprint` (HMAC-SHA256 of card number, expiry, amount, currency, keyed by `gateway.fingerprint-secret`) to `payments`, with a unique constraint on (merchant_id, request_key). Record the payment as `in_progress` before calling the bank (no full card number or CVV stored yet; S07 adds them), then set the bank's result. On a key conflict: `in_progress` gives 409 `in_progress`, a different fingerprint gives 409 `key_reused`, a matching one returns 200 with the existing payment without contacting the bank. Simulated bank digit 6 (authorized after `bank.slow-delay`) for the concurrent-duplicate test: two threads call MockMvc at once with the same key. Docs: README request-key behavior, 409 responses, bank digit 6.
- **Extra checks:** none
- **Commit:** `feat: protect payments against duplicate requests`

### S06: Bank unavailable
- **Status:** `DONE`
- **Covers:** FR-008, BR-002, BR-011 (unavailable part); AC-007
- **Depends on:** S05
- **Branch:** `feat/payment-authorization-s06-bank-unavailable`
- **Scope:** Simulated bank digit 2 per ADR-0004 (unavailable the first time it sees the card number, remembered in memory, then authorized), signaled as "request never reached the bank". The gateway deletes the `in_progress` payment and returns 503 `bank_unavailable`; a retry with the same key reaches the bank and is charged once. Docs: README 503 response and bank digit 2.
- **Extra checks:** none
- **Commit:** `feat: report an unavailable bank as a retryable failure`

### S07: Pending payments and automatic retries
- **Status:** `DONE`
- **Covers:** FR-009, FR-010 (without the retry limit), FR-012, BR-001, BR-002, BR-006 (definite-answer part), BR-013, NFR-002, NFR-003; AC-008, AC-009, AC-010, AC-015, AC-018 (definite-answer part)
- **Depends on:** S06
- **Branch:** `feat/payment-authorization-s07-pending-retries`
- **Scope:** Per ADR-0004 and ADR-0005: simulated bank digits 3 (charges, reply lost on the first attempt) and 4 (first attempt never received), signaled as "outcome unknown". Store the full card number and CVV when the payment is recorded and clear them on a definite answer. An unknown outcome sets `pending` and returns 202; a repeat with the same key returns 200 `pending`. A `@Scheduled` fixed-delay job re-sends due pending payments with the same payment ID, counting automatic retries and setting the next attempt time; interval `gateway.retry.interval`, default 5 s (integration tests use 100 ms and Awaitility). At startup, `in_progress` payments become `pending`. The restart test (AC-015) writes pending and in-progress payments into a database file, then starts the application on it. Docs: README pending status, automatic retries, `gateway.retry.interval`, bank digits 3 and 4.
- **Extra checks:** Manual restart smoke test: run the jar with a long `gateway.retry.interval`, submit a card ending in 4, stop the gateway, start it again and see the payment become `authorized`.
- **Commit:** `feat: retry pending payments automatically`

### S08: Unresolved after 10 retries
- **Status:** `DONE`
- **Covers:** FR-011, FR-010 (retry limit), BR-002, BR-006, BR-013; AC-011, AC-018
- **Depends on:** S07
- **Branch:** `feat/payment-authorization-s08-unresolved`
- **Scope:** Simulated bank digit 5 (never answers). After the 10th automatic retry without a definite answer (11 bank requests in all), the payment becomes `unresolved`, its full card number and CVV are cleared, and no further retries are sent; a repeat with the same key returns 200 `unresolved`, never `declined`. Docs: README unresolved status and bank digit 5.
- **Extra checks:** none
- **Commit:** `feat: mark payments unresolved after 10 automatic retries`

### S09: Postman end-to-end collection for the existing payment endpoints
- **Status:** `DONE`
- **Covers:** FR-001, FR-002, FR-003, FR-004, BR-004, BR-005, BR-008, BR-012; AC-001, AC-002, AC-003, AC-012, AC-013, AC-017
- **Depends on:** S03, S04
- **Branch:** `test/payment-authorization-s09-postman-collection`
- **Scope:** Added on 2026-12-01 to backfill the plan's Postman collection for the endpoints S02 to S04 delivered; it runs before S05, and S05 to S08 extend the collection. Create `postman/payment-gateway.postman_collection.json` and the environments `postman/local.postman_environment.json` and `postman/staging.postman_environment.json`, each with an empty `baseUrl` that the engineer fills in. One folder, `Payments`, with a request per endpoint and case: authorized submit and retrieve (AC-001); declined card ending in 1, submit and retrieve (AC-002); past expiry plus JPY returns 422 with both errors and nothing retrievable (AC-003); expiry this month accepted and last month rejected, with dates computed from today's UTC date in pre-request scripts (AC-017); another merchant's payment, an unknown ID and a malformed ID return 404 (AC-013); missing `X-Merchant-Id` returns 400 on POST and GET; malformed JSON returns 422 `body`. Every `pm.test` names its `AC-###`, and every response is checked for no full card number or CVV (AC-012). No API deletes payments (BR-009), so instead of deleting its data each run generates its own `merchantId` and `otherMerchantId` in a collection pre-request script and never sees another run's payments; no secret variables until merchant credentials are specified. Docs: README "End-to-end tests" section (import, set `baseUrl`, run).
- **Extra checks:** the collection and both environment files parse as JSON (the collection isn't run).
- **Commit:** `test: add Postman end-to-end collection for payments`

### S10: Resume payments before accepting requests
- **Status:** `DONE`
- **Covers:** FR-012, BR-001; AC-015, AC-021
- **Depends on:** none
- **Branch:** `fix/payment-authorization-s10-startup-resume`
- **Scope:** Added on 2026-12-04 for the audit findings on the startup race and the untested retry limit after a restart. Today `PendingPaymentRetrier.retryDuePayments` calls `resumeAtStartup` on its first poll, which Spring schedules only after the web server has started, so a live `in_progress` payment can be turned pending and sent to the bank a second time. `PendingPaymentRetrier` implements `SmartInitializingSingleton` and calls `payments.resumeAtStartup` in `afterSingletonsInstantiated()`, which runs after the schema initializer and before the web server and scheduler start; remove the `resumed` flag and the resume call from `retryDuePayments`, so the job only polls `pending` rows (ADR-0005 unchanged). Update the class Javadoc (FR-012, ADR-0005). New integration test for AC-021: with `gateway.retry.interval=50ms`, insert an `in_progress` row (card ending in 0) into the running application, wait several polls, assert it is still `in_progress` and `bank_requests` has no row for it. New `RestartRetryIT` case for "within the same 10-retry limit" (AC-015): seed a `pending` card ending in 5 with `retries = 9`, restart, assert it becomes `unresolved` with `retries = 10`, exactly one bank request was attempted after the restart, and `card_number` and `cvv` are NULL. Docs: none (the README's restart description stays accurate). Postman: none.
- **Extra checks:** Manual restart smoke test: run the jar with a long `gateway.retry.interval`, submit a card ending in 4, stop the gateway, start it again and see the payment become `authorized` (also closes that part of the audit's Extra-checks finding).
- **Commit:** `fix: resume left-over payments before accepting requests`

### S11: Treat an unexpected bank error as an unknown outcome
- **Status:** `DONE`
- **Covers:** FR-007, FR-010, FR-011, BR-002, BR-006, BR-015; AC-020
- **Depends on:** S10 (both change `PendingPaymentRetrier`)
- **Branch:** `fix/payment-authorization-s11-unexpected-bank-errors`
- **Scope:** Added on 2026-12-04 for the audit finding on unexpected exceptions. Today an exception from `bank.charge` other than `BankUnavailableException` or `BankNoReplyException` leaves the payment `in_progress` until a restart (every repeat gets `409 in_progress`, the CVV stays stored), and in the retry job it aborts the cycle, so the same payment comes first every time and blocks the rest. In `PaymentService.submit`, catch `RuntimeException` from `bank.charge`, log it with the payment ID only (never card data), call `markPending` and return 202 `pending` (BR-015, BR-002). In `PendingPaymentRetrier.retryDuePayments`, catch `RuntimeException` per payment, log it and count it as a failed retry (`retryFailed`, or `markUnresolved` after the 10th, FR-011). New integration test for AC-020: `@Import` a `@TestConfiguration` with a `@Primary` `Bank` that wraps `SimulatedBank`, always throws `IllegalStateException` for one card number and counts its calls; short `gateway.retry.interval`. Docs: one sentence in README "Pending payments": an unexpected bank error is also treated as an unknown outcome. Postman: none (the simulated bank can't produce this error).
- **Extra checks:** none
- **Commit:** `fix: treat unexpected bank errors as an unknown outcome`

### S12: Make the Postman retry waits reliable
- **Status:** `DONE`
- **Covers:** AC-008, AC-009, AC-011
- **Depends on:** none
- **Branch:** `test/payment-authorization-s12-postman-retry-waits`
- **Scope:** Added on 2026-12-04 for the audit finding on Postman timing. A pending payment is due 5 s after submit and the fixed-delay job picks it up at its first poll after that, 5 to 10 s after submit; 10 retries take up to about 55 s. In `postman/payment-gateway.postman_collection.json`, raise every single-retry `setTimeout` (before `Lost reply: authorized after the automatic retry` and any other single-retry check) from 7000 to 12000 ms, and the one before `Unresolved after 10 automatic retries` from 60000 to 75000 ms. Docs: README "End-to-end tests" (`README.md:150`): the waits are 2 x interval plus a margin, so keep `gateway.retry.interval` at 5 s or shorter.
- **Extra checks:** the collection parses as JSON; the engineer runs the `Pending payments` folder against a gateway at the default interval.
- **Commit:** `test: wait long enough for automatic retries in Postman`

### S13: Fix the stale docs
- **Status:** `DONE`
- **Covers:** BR-005, BR-013
- **Depends on:** none
- **Branch:** `docs/payment-authorization-s13-stale-docs`
- **Scope:** Added on 2026-12-04 for the audit finding on stale docs. `README.md:68`: add `in_progress` to the statuses, returned by `GET /payments/{id}` while the first bank call runs (ADR-0003). `README.md:84` and the `RequestFingerprint` Javadoc: the fingerprint is how keys are matched; the full card number is stored only until the payment is final (BR-013, ADR-0005), and only the last four digits are returned (BR-005). `CLAUDE.md` is also stale but is the engineer's to update. Postman: none.
- **Extra checks:** none
- **Commit:** `docs: describe stored card data and in_progress status`

### S14: Count only bank errors as failed retries
- **Status:** `NOT STARTED`
- **Covers:** BR-015, BR-016, FR-010, FR-011; AC-022
- **Depends on:** none
- **Branch:** `fix/payment-authorization-s14-narrow-retry-catch`
- **Scope:** Added on 2026-12-04 for the audit finding on the retrier's wide catch. Today the `catch (RuntimeException)` in `PendingPaymentRetrier.retryDuePayments` also wraps `payments.finishAfterRetry`, so a database error while the bank's answer is stored counts as a failed retry, and on the 10th the payment becomes `unresolved` although the bank answered. Keep only `bank.charge` in the existing `try`, with its handling unchanged. Call `finishAfterRetry` after it, in its own per-payment `catch (RuntimeException)` that logs "could not store the bank's answer" with the payment ID only (never card data) and moves on to the next payment, calling neither `retryFailed` nor `markUnresolved`: the payment stays pending and due, and the next poll re-sends it with the same payment ID (BR-016, ADR-0004). Update the class Javadoc to cite BR-016. New integration test for AC-022 with `gateway.retry.interval=50ms`: submit two cards ending in 4; before the first retry, create the SQLite trigger `BEFORE UPDATE ON payments WHEN OLD.id = '<first>' AND NEW.status IN ('authorized','declined') BEGIN SELECT RAISE(ABORT, 'test'); END`; assert the second payment becomes `authorized` and, over several polls, the first stays `pending` with `retries = 0`; drop the trigger and assert the first becomes `authorized` with `card_number` and `cvv` NULL and `bank_requests` showing it charged once. Docs: one sentence in README "Pending payments": if the bank's answer can't be stored, the payment stays pending and the next retry, which doesn't count against the limit, sends it again. Postman: none (the simulated bank can't produce this failure).
- **Extra checks:** none
- **Commit:** `fix: count only bank errors as failed retries`

### S15: Guard resuming at startup with a test
- **Status:** `NOT STARTED`
- **Covers:** FR-012, BR-001; AC-015, AC-021, AC-023
- **Depends on:** none
- **Branch:** `test/payment-authorization-s15-startup-resume-order`
- **Scope:** Added on 2026-12-04 for the audit finding that `InProgressNotRetriedIT` would also pass against the code from before S10, so nothing guards the startup ordering S10 fixed. New `StartupResumeOrderIT`: like `RestartRetryIT`, seed a `@TempDir` database file with an `in_progress` row (card ending in 0) before the context starts. `@Import` a `@TestConfiguration` whose `TaskScheduler` bean records each scheduled task but never runs it (Boot's own scheduler backs off when a `TaskScheduler` bean exists). When the retry job is scheduled, it reads the seeded row's status and `next_attempt_at` through a plain JDBC connection to the database file, not the application's one-connection pool. Assert that the scheduler received the retry job; that at that moment the row was already `pending` with `next_attempt_at` at or before now; and that once the context has started it is still `pending` and `bank_requests` has no row for it. Against the pre-S10 code (resume on the first poll), the row would stay `in_progress` and the test would fail. No production code changes. Docs: none. Postman: none.
- **Extra checks:** none
- **Commit:** `test: guard resuming payments before the retry job starts`

## Risks
- SQLite with one connection: a bank call made inside a transaction or while holding the connection would block every other request (ADR-0002). S05's concurrency test catches it.
- Timing-based tests (slow bank, retries) can be flaky. Tests use short configured intervals and generous Awaitility timeouts.
- MockMvc runs no servlet container or `/error` page: every error body must come from the `@RestControllerAdvice`, and the real HTTP path is checked only by the S01 and S02 extra checks.
- Gradle isn't installed: S01 takes the wrapper files from a Spring Initializr project.
- The Postman collection is never run by the test commands, so it drifts from the API unless every endpoint task updates it.
- S05 and S07 are the largest tasks and may take longer than ten minutes to review.
- The simulated bank remembers "unavailable once" only in memory, so a card ending in 2 fails once more after a restart (simulator only).
- `in_progress` is a status the spec doesn't name; it reuses FR-007's "in progress" wording for a payment retrieved while its first bank call is under way.
- The old branch `docs/plan-payment-authorization` from PR #2 (merged) still exists locally but no longer on `origin`, and the old local branch `feat/payment-authorization` holds an unmerged setup commit from the removed plan, which this plan supersedes.
- S10 relies on `afterSingletonsInstantiated()` running after the SQL schema initializer; if it didn't, startup on a fresh database would fail, which every integration test would catch.
- S11 catches `RuntimeException` around the bank call, so a programming error there shows up as a pending payment rather than a 500. The log line keeps it visible.
- S12's 75 s wait makes a full Postman run slower.
- S14 re-sends a payment whose answer can't be stored at every poll, at the retry interval, without a limit because those failures don't count. The bank's repeat recognition keeps it charged once, and the error log keeps the problem visible.
- S15 relies on Boot's scheduler backing off when a `TaskScheduler` bean exists. If it didn't, the test would fail because the retry job isn't scheduled on the test's scheduler.
- Not covered by any task: the audit's Extra-checks finding (the engineer runs the S01 jar and S02 curl checks and records them in `verification.md`; S10's extra check covers the restart one) and the stale `CLAUDE.md`, which the engineer updates.
