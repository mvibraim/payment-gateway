# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A simulated payment gateway: a Java 25 / Spring Boot 4 JSON HTTP API that authorizes card payments against an in-process simulated bank and stores them in a SQLite file. It uses no real money and no real card data (NFR-001). `README.md` documents the API as it is implemented today.

## Commands

Run these from the repository root. On Windows PowerShell, use `.\gradlew.bat` instead of `./gradlew`. Gradle isn't installed, so always use the wrapper.

| Command | What it does |
|---|---|
| `./gradlew build` | Full gate: compiles with `-Xlint:all -Werror`, runs `spotlessCheck`, `checkstyleMain` and `checkstyleTest`, runs both test suites, builds the jar |
| `./gradlew test` | Unit suite only (package `com.example.gateway.unit`, no Spring) |
| `./gradlew integrationTest` | Integration suite only (package `com.example.gateway.integration`) |
| `./gradlew test --tests "com.example.gateway.unit.PaymentValidatorTest.cardNumberLengthBounds"` | One unit test class or method |
| `./gradlew integrationTest --tests "*RetrievePaymentIT"` | One integration test class |
| `./gradlew spotlessApply` | Reformats every Java file in place |
| `./gradlew bootRun` | Runs the gateway on port 8080. The database is at `gateway.db.path` (default `data/payment-gateway.db`) |

The package decides which suite runs a test: `unit` runs under `test` and `integration` under `integrationTest`. Both live in the `test` source set. `--tests` filters only inside the task you name, so sending an integration class to `test` fails with "No tests found for given includes".

## Architecture

All code is in one flat package, `com.example.gateway`. A request goes through these steps:

`PaymentController` (checks `X-Merchant-Id`, runs `PaymentValidator`) → `PaymentService` → `Bank.charge(...)` → `PaymentRepository.insert(...)`

- **Errors:** the controller throws `MissingMerchantException`, `ValidationException` or `PaymentNotFoundException`. `ApiExceptionHandler` (`@RestControllerAdvice`) is the only place that builds error bodies (ADR-0003). Every error body must come from there, because MockMvc tests have no `/error` page to fall back on (ADR-0001).
- **Validation:** `PaymentRequest` has boxed, nullable fields, so missing fields reach `PaymentValidator`, which reports every failure together as a 422. Jackson rejects malformed JSON, wrongly typed values and fractional amounts (`spring.jackson.deserialization.accept-float-as-int=false`), and the handler turns each of these into a single error with `field` `body`.
- **Time:** a UTC `Clock` bean (`ClockConfig`) decides today's date for card expiry. Inject it instead of calling `now()` so tests can fix the date.
- **Persistence:** SQLite through `JdbcClient` (no JPA). `DatabaseConfig` builds a Hikari pool with exactly one connection, so writes happen one at a time. Never call the bank inside a transaction or while holding the connection, or every other request blocks (ADR-0002). Enforce uniqueness rules with database constraints, not checks in code. Tables are defined in `src/main/resources/schema.sql` with `CREATE TABLE IF NOT EXISTS` and applied at every startup. There are no migrations, so a column change doesn't reach an existing database file (delete `data/` locally).
- **Simulated bank:** `SimulatedBank` implements `Bank`, and the card number's last digit picks the outcome. It keeps its own `bank_requests` table, keyed by payment ID, so a repeated request isn't charged twice. Gateway code never reads that table. Integration tests read it to assert "charged exactly once". A real bank would be a new `Bank` implementation.
- **Card data:** only the last four digits and the expiry are stored or returned (BR-005). Integration tests assert that the full card number and CVV appear in no response and in no `payments` column.
- **Visibility:** unit tests are in a different package (`...unit`), so anything they use must be `public`: `PaymentValidator`, `PaymentRequest`, `FieldError`, `Bank`, `BankResult` and `SimulatedBank.outcomeFor`. Keep everything else package-private.

## Tests

- Unit tests construct classes directly, without Spring.
- Integration test classes are named `*IT` and share one setup: `@SpringBootTest`, `@AutoConfigureMockMvc` and `@DirtiesContext(classMode = AFTER_CLASS)`, plus a `static @TempDir` with a `@DynamicPropertySource` that points `gateway.db.path` at a fresh SQLite file. Requests go through MockMvc and are checked with `jsonPath` and AssertJ. To fix today's date, `@Import` a `@TestConfiguration` with a `@Primary` `Clock` bean (see `RejectInvalidPaymentIT`).
- Spring Boot 4 and Spring Framework 7 use different names than Boot 3. For example: `org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc`, `ResponseEntity.unprocessableContent()` and `status().isUnprocessableContent()`.
- `postman/` holds an end-to-end collection that you run by hand against a running gateway. Gradle doesn't run it. Each `pm.test` names the AC it checks. When an endpoint changes, update the collection too, or it drifts from the API.

## Code style

- Palantir Java Format (through Spotless; 4 spaces, 120 columns) owns layout. Checkstyle (`config/checkstyle/checkstyle.xml`) checks everything else and has no layout rules. A failure in either fails the build. To suppress a one-off Checkstyle finding, use `@SuppressWarnings("checkstyle:<CheckName>")`.
- A `PostToolUse` hook (`.claude/settings.json` → `.claude/hooks/format-java.sh`) runs `spotlessApply` on every `.java` file you Write or Edit. The file on disk can therefore differ from what you wrote, so re-read it before you Edit it again. If the hook exits with code 2, the file didn't parse.
- `-Xlint:all -Werror` turns every compiler warning into a build failure. For example, exceptions need a `serialVersionUID`, and fields in them that can't be serialized must be `transient`.
- Javadoc and comments cite requirement and decision IDs (`BR-004`, `FR-004`, `ADR-0002`). Keep doing so.
- Line endings are LF everywhere except `*.bat` files (`.gitattributes`, `.editorconfig`). `*.kts` files are indented with tabs.

## How work is planned and delivered

Work moves from spec to plan, ADRs, tasks and verification, all under `docs/`:

- `docs/specs/payment-authorization.md` is the current spec. Its requirements have IDs: FR-, BR-, NFR-, AC-, A- and Q-. `docs/specifications/payment-gateway.md` is the older, broader spec that it was cut from, and also covers phase 3 (refunds, transaction history, daily summaries).
- `docs/plans/<plan>/plan.md` splits the work into tasks `S01`, `S02` and so on. Each task lists its Status, the IDs it covers, its dependencies, its branch, its scope (including which README and Postman sections to update) and its exact commit message. `docs/plans/<plan>/verification.md` records audit evidence.
- `docs/adr/` holds the decisions. **ADR-0003 to ADR-0005 describe the target design, not only what is built.** In the payment-authorization plan, S01 to S04 and S09 are done. S05 to S08 haven't started; they add the `Idempotency-Key` header, the `in_progress`, `pending` and `unresolved` statuses, the `@Scheduled` retry job, bank digits 2 to 6, and keeping card data until a payment is final. Before implementing a task, read its ADRs and its Scope in the plan. The README describes only current behavior.
- Branch names follow `<type>/<plan>-<task>-<slug>`, for example `feat/payment-authorization-s05-request-keys`. Commit messages use conventional prefixes (`feat:`, `build:`, `docs:`, `test:`, `style:`). PRs are merged with a merge commit, never squashed, so the hashes listed in `.git-blame-ignore-revs` stay valid.
