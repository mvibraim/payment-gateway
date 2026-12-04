# Verification: payment-authorization

## Findings
| Severity | ID or task | Finding and evidence | Next action | Status |
|---|---|---|---|---|
| medium | S07, S08; AC-008, AC-009, AC-011 | Unverified concern (from reading the code; the collection wasn't run). The Postman request `Lost reply: authorized after the automatic retry` waits 7 s for the first retry. `PaymentService.submit` sets `next_attempt_at` = submit + 5 s, and the fixed-delay job (`PendingPaymentRetrier`, every 5 s) picks the payment up at its first poll after that, which can be anywhere from 5 to 10 s after the submit. Both `... authorized after the automatic retry` checks therefore fail in about 3 of 5 runs at the default interval. The 60 s wait in `Unresolved after 10 automatic retries` leaves only a few seconds over the worst case of about 55 s. `README.md:150` gives the same 7 s reasoning. | Wait at least 2 x interval plus a margin (for example 12 s, and 75 s for unresolved), or poll with `pm.execution.setNextRequest` until the status changes or a deadline passes. Update `README.md:150` to match. | open |
| low | S07; FR-012, BR-001, ADR-0005 | Unverified concern. `PendingPaymentRetrier.retryDuePayments` (lines 48-51) turns `in_progress` into `pending` on its first poll. Spring registers scheduled tasks on `ContextRefreshedEvent`, which comes after the web server has started, so a request that arrives in that gap has its live `in_progress` row made due, and the retrier sends it to the bank while the original call is still running. `SimulatedBank.charge` reads `bank_requests` and then inserts into it in two separate statements, so the second insert fails with a duplicate key. Then either the merchant gets a 500 that `ApiExceptionHandler` didn't build, or the retry cycle stops. The primary key on `bank_requests` still prevents a second charge, but ADR-0005 assumes that only a stopped process leaves a payment `in_progress`, and this race breaks that assumption. | Resume payments before the web server starts, for example in a bean that runs after the schema initializer (`@DependsOn` on the SQL init bean plus `InitializingBean`), and leave the retrier to poll only. Add a test showing that a payment submitted right after startup isn't sent to the bank twice. | open |
| low | S05, S07, S08; FR-007, FR-010, FR-011, BR-006 | Unverified concern. Unexpected exceptions aren't handled per payment. In `PaymentService.submit` (lines 57-67), any exception from `bank.charge` other than `BankUnavailableException` or `BankNoReplyException` leaves the row `in_progress` until the gateway restarts. Until then every repeat gets `409 in_progress` and the CVV stays stored. In `PendingPaymentRetrier.retryDuePayments` (lines 52-64), one such exception stops the whole cycle. `findDue` orders by `next_attempt_at`, so the same payment comes first again on every cycle, and a payment that fails every time blocks all other pending payments and never becomes `unresolved`. | In the retrier, catch `RuntimeException` for each payment, log it and count it as a failed retry. In `submit`, treat an unexpected bank exception as an unknown outcome (`markPending`, BR-002). Cover both with tests that use a `Bank` spy that throws. | open |
| low | S05, S07; BR-013, ADR-0005 | Proven: some docs are stale. `CLAUDE.md` says S05 to S08 "haven't started", and its request flow ends in `PaymentRepository.insert(...)`, while the code calls `insertIfKeyIsNew` before the bank call. `README.md:84` and the Javadoc of `RequestFingerprint` say the card number isn't stored, but since S07 it is stored until the payment is final (`schema.sql`, `README.md:94`). `README.md:68` lists the statuses without `in_progress`, which `GET /payments/{id}` returns while the first bank call is running (ADR-0003). | The engineer updates `CLAUDE.md` (CodeHelm doesn't edit it). Fix `README.md:68`, `README.md:84` and the `RequestFingerprint` Javadoc. | open |
| low | S07; FR-012, AC-015 | Test gap. FR-012 and AC-015 require retries after a restart to stay "within the same 10-retry limit". `RestartRetryIT` seeds every row with `retries = 0` and only uses cards that succeed, so the limit is never tested after a restart. The code keeps the count (`resumeAtStartup` doesn't reset `retries`), but no test runs that path. | Add a case to `RestartRetryIT` that seeds a pending card ending in 5 with `retries = 9`, then asserts the payment becomes `unresolved` after exactly one more bank request. | open |
| low | S01, S02, S07 (Extra checks) | Evidence gap. These Extra checks weren't run in this audit, because permission to start the jar was denied, and no earlier report of them exists: S01 `java -jar` starts and creates the database file; S02 curl smoke test with one authorized and one declined payment; S07 manual restart smoke test with a card ending in 4. The S01 `./gradlew --version` check and the S09 JSON parse check did run and pass. | The engineer runs the three checks against `build/libs/payment-gateway-0.0.1-SNAPSHOT.jar` and records the results here. | open |

## Evidence
Every row's test result comes from `./gradlew clean build` at `88f6220` on 2026-12-04: exit 0, compile with `-Xlint:all -Werror`, `spotlessCheck`, `checkstyleMain` and `checkstyleTest` passed, `test` ran 16 of 16, and `integrationTest` ran 43 of 43 with no skips.

| ID | Task | Code | Test (command and result) | Status |
|---|---|---|---|---|
| FR-001 | S02 | `PaymentController.submit`, `PaymentRequest` | `SubmitPaymentIT.validPaymentIsAuthorizedAndChargedOnce`: pass | VERIFIED |
| FR-002 | S02 | `PaymentService.submit`, `SimulatedBank.charge` | `SubmitPaymentIT.validPaymentIsAuthorizedAndChargedOnce`, `declinedPaymentIsReportedDeclinedAndNotCharged`: pass | VERIFIED |
| FR-003 | S03 | `PaymentController.retrieve`, `PaymentRepository.find` | `RetrievePaymentIT.authorizedPaymentCanBeRetrieved`: pass | VERIFIED |
| FR-004 | S04 | `PaymentValidator`, `ApiExceptionHandler.invalid`/`unreadable` | `RejectInvalidPaymentIT` (7), `SubmitPaymentIT.rejectedRequestIsNotSentToTheBankOrRecorded`, `PaymentValidatorTest` (11): pass | VERIFIED |
| FR-005 | S05 | `PaymentService.existing`, `insertIfKeyIsNew` | `RequestKeyIT.repeatWithSameKeyAndDetailsReturnsTheOriginalPaymentWithoutChargingAgain`: pass | VERIFIED |
| FR-006 | S05 | `PaymentService.existing` → `KeyReusedException` | `RequestKeyIT.sameKeyWithDifferentDetailsIsRejectedAndTheOriginalIsUnchanged`, `sameKeyWithADifferentCardIsRejected`: pass | VERIFIED |
| FR-007 | S05 | `UNIQUE (merchant_id, request_key)`, `PaymentInProgressException` | `RequestKeyIT.duplicateArrivingWhileTheOriginalIsProcessingGetsInProgressAndIsChargedOnce`: pass. See finding on unexpected exceptions. | VERIFIED |
| FR-008 | S06 | `PaymentService.submit` deletes the row on `BankUnavailableException`; 503 handler | `BankUnavailableIT` (2): pass | VERIFIED |
| FR-009 | S07 | `PaymentService.submit` → `markPending`; controller returns 202 | `PendingPaymentIT.lostReplyIsPendingNeverDeclinedAndTheCardWasCharged`, `requestTheBankNeverReceivedIsPendingWithNothingCharged`: pass | VERIFIED |
| FR-010 | S07, S08 | `PendingPaymentRetrier`, `MAX_RETRIES = 10` | `AutomaticRetryIT` (3); `UnresolvedPaymentIT` asserts 11 bank calls and `retries = 10`: pass | VERIFIED |
| FR-011 | S08 | `PaymentRepository.markUnresolved` | `UnresolvedPaymentIT.paymentBecomesUnresolvedAfterTheTenthRetryAndNothingMoreIsSent`: pass | VERIFIED |
| FR-012 | S07 | `PaymentRepository.resumeAtStartup`, `PendingPaymentRetrier.resumeAtStartup` | `RestartRetryIT` passes for resume and charge-once; the retry limit after a restart is untested (finding) | NOT VERIFIED |
| FR-013 | S05 | `PaymentValidator.validateRequestKey` | `RequestKeyIT.emptyAndTooLongKeysAreRejectedAndA255CharacterKeyIsAccepted`, `missingKeyAndShortCvvAreBothReportedAndNothingReachesTheBank`: pass | VERIFIED |
| BR-001 | S05, S07 | Unique key constraint; `bank_requests` keyed by payment ID | `RequestKeyIT`, `AutomaticRetryIT`, `BankUnavailableIT`, `RestartRetryIT` count `charged = 1`: pass. See finding on the startup race. | VERIFIED |
| BR-002 | S06, S07, S08 | Exceptions with no definite answer never map to `declined` | `PendingPaymentIT`, `BankUnavailableIT`, `UnresolvedPaymentIT`: pass | VERIFIED |
| BR-003 | S03 | Only `pending` rows are retried (`findDue`) | `RetrievePaymentIT.declinedPaymentStaysDeclinedWhenRetrieved`, `RequestKeyIT.repeatOfADeclinedPaymentStaysDeclined`: pass | VERIFIED |
| BR-004 | S03 | `PaymentRepository.find` filters by `merchant_id` | `RetrievePaymentIT.anotherMerchantsPaymentIsReportedNotFound`: pass | VERIFIED |
| BR-005 | S02, S03 | `Payment.Card` holds only last4 and expiry | `RetrievePaymentIT.submitAndRetrieveResponsesNeverExposeFullCardNumberOrCvv`, `SubmitPaymentIT.storedPaymentHoldsNoFullCardNumberOrCvv`: pass | VERIFIED |
| BR-006 | S07, S08 | `finish`, `finishAfterRetry` and `markUnresolved` clear `cvv` | `AutomaticRetryIT.paymentWithADefiniteAnswerNeverHoldsCardData`, `UnresolvedPaymentIT`, `RestartRetryIT`: pass | VERIFIED |
| BR-007 | S02 | One `currency` column; no conversion code | `SubmitPaymentIT`, `RetrievePaymentIT` return the submitted currency: pass | VERIFIED |
| BR-008 | S04 | `PaymentValidator` | `PaymentValidatorTest` (11), `RejectInvalidPaymentIT` (7): pass | VERIFIED |
| BR-009 | S05 | The only delete is `PaymentRepository.delete`, called for an unavailable bank (BR-011) | Repeat tests in `RequestKeyIT` and `UnresolvedPaymentIT`: pass | VERIFIED |
| BR-010 | S05 | `UNIQUE (merchant_id, request_key)` | `RequestKeyIT.sameKeyFromTwoMerchantsCreatesTwoPayments`: pass | VERIFIED |
| BR-011 | S04, S06 | The validator runs before the service; the row is deleted on an unavailable bank | `RejectInvalidPaymentIT.pastExpiryAndUnsupportedCurrencyAreBothReportedAndNothingIsRecorded`, `BankUnavailableIT` (2): pass | VERIFIED |
| BR-012 | S04 | `YearMonth.now(clock)` in `PaymentValidator.validateExpiry` | `RejectInvalidPaymentIT.cardExpiringThisMonthIsAcceptedAndOneExpiredLastMonthIsRejected` (fixed clock), `PaymentValidatorTest`: pass | VERIFIED |
| BR-013 | S07, S08 | `card_number` is cleared together with `cvv` | `AutomaticRetryIT`, `UnresolvedPaymentIT`, `RestartRetryIT`: pass | VERIFIED |
| BR-014 | S05 | `RequestFingerprint` leaves out the CVV | `RequestKeyIT.sameKeyWithADifferentCvvReturnsTheOriginalPayment`: pass | VERIFIED |
| NFR-001 | S02 | `SimulatedBank` is the only `Bank`; no outbound calls | Code inspection; build passes | VERIFIED |
| NFR-002 | S02, S05 to S08 | `SimulatedBank` last-digit outcomes 1 to 6 | `SimulatedBankOutcomeTest` (4); one IT per digit: pass | VERIFIED |
| NFR-003 | S07 | `gateway.retry.interval` (default `5s` in `application.properties` and `@Value`) | `AutomaticRetryIT` at 100 ms, `UnresolvedPaymentIT` at 50 ms: pass | VERIFIED |
| AC-001 | S02, S03 | as FR-001 to FR-003 | `SubmitPaymentIT.validPaymentIsAuthorizedAndChargedOnce`, `RetrievePaymentIT.authorizedPaymentCanBeRetrieved`: pass | VERIFIED |
| AC-002 | S02, S03 | as FR-002, BR-003 | `SubmitPaymentIT.declinedPaymentIsReportedDeclinedAndNotCharged`, `RetrievePaymentIT.declinedPaymentStaysDeclinedWhenRetrieved`: pass | VERIFIED |
| AC-003 | S04 | as FR-004 | `RejectInvalidPaymentIT.pastExpiryAndUnsupportedCurrencyAreBothReportedAndNothingIsRecorded`: pass | VERIFIED |
| AC-004 | S05 | as FR-005 | `RequestKeyIT.repeatWithSameKeyAndDetailsReturnsTheOriginalPaymentWithoutChargingAgain`: pass | VERIFIED |
| AC-005 | S05 | as FR-006 | `RequestKeyIT.sameKeyWithDifferentDetailsIsRejectedAndTheOriginalIsUnchanged`: pass | VERIFIED |
| AC-006 | S05 | as FR-007 | `RequestKeyIT.duplicateArrivingWhileTheOriginalIsProcessingGetsInProgressAndIsChargedOnce` (201 + 409, one charge): pass | VERIFIED |
| AC-007 | S06 | as FR-008 | `BankUnavailableIT` (2): pass | VERIFIED |
| AC-008 | S07 | as FR-009, FR-010 | `PendingPaymentIT.lostReplyIsPendingNeverDeclinedAndTheCardWasCharged`, `AutomaticRetryIT.lostReplyBecomesAuthorizedAfterTheAutomaticRetryAndIsChargedOnce`: pass | VERIFIED |
| AC-009 | S07 | as FR-009, FR-010 | `AutomaticRetryIT.requestTheBankNeverReceivedIsProcessedOnceByTheRetry`: pass | VERIFIED |
| AC-010 | S07 | `PaymentService.existing` returns the pending payment | `PendingPaymentIT.repeatWhilePendingReturnsThePendingPaymentWithoutAnotherBankRequest`: pass | VERIFIED |
| AC-011 | S08 | as FR-011 | `UnresolvedPaymentIT.paymentBecomesUnresolvedAfterTheTenthRetryAndNothingMoreIsSent`: pass | VERIFIED |
| AC-012 | S03, S07 | as BR-005 | `RetrievePaymentIT.submitAndRetrieveResponsesNeverExposeFullCardNumberOrCvv`, `PendingPaymentIT.pendingPaymentKeepsTheCardDataOnlyInTheDatabase`: pass | VERIFIED |
| AC-013 | S03 | as BR-004 | `RetrievePaymentIT.anotherMerchantsPaymentIsReportedNotFound`, `unknownIdIsNotFound`, `malformedIdIsNotFound`: pass | VERIFIED |
| AC-014 | S05 | as BR-010 | `RequestKeyIT.sameKeyFromTwoMerchantsCreatesTwoPayments`: pass | VERIFIED |
| AC-015 | S07 | as FR-012 | `RestartRetryIT.pendingAndInProgressPaymentsAreRetriedAfterARestartAndChargedOnce` passes; "within the limit" is untested (finding) | NOT VERIFIED |
| AC-016 | S05 | as FR-013 | `RequestKeyIT.missingKeyAndShortCvvAreBothReportedAndNothingReachesTheBank`: pass | VERIFIED |
| AC-017 | S04 | as BR-012 | `RejectInvalidPaymentIT.cardExpiringThisMonthIsAcceptedAndOneExpiredLastMonthIsRejected`: pass | VERIFIED |
| AC-018 | S07, S08 | as BR-006, BR-013 | `AutomaticRetryIT.paymentWithADefiniteAnswerNeverHoldsCardData` (authorized and declined), `UnresolvedPaymentIT`: pass | VERIFIED |
| AC-019 | S05 | as BR-014 | `RequestKeyIT.sameKeyWithADifferentCvvReturnsTheOriginalPayment`: pass | VERIFIED |

## Audit log
| Date | Revision | Scope | Summary | Open findings |
|---|---|---|---|---|
| 2026-12-04 | 88f62206b182da5170a380084b29635d3770d027 | full | Spec and ADR-0001 to ADR-0005 are unchanged since `37b4328`. `./gradlew clean build` passes (16 unit, 43 integration). 47 of 49 criteria are VERIFIED; FR-012 and AC-015 are NOT VERIFIED because the retry limit after a restart is untested. No failure was demonstrated. The jar and curl Extra checks weren't run. | 6 (1 medium, 5 low) |
