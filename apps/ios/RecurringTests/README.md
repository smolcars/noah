# Native iOS recurring payments

Tests for recurring payments: schedule math, RN storage compatibility, the
durable occurrence journal, and the executor and its triggers. Android's equivalent is
[apps/android/RecurringTests/README.md](../../android/RecurringTests/README.md).

## What the suites cover

All suites live in `NoahTests`:

- **Schedule math and fee policy:** `RecurringScheduleTests`,
  `RecurringTimestampTests`, `RecurringFeePolicyTests`, `RecurringParityTests`.
- **RN storage compatibility:** `RecurringStoreTests`, `RecurringVersionTests`,
  `RecurringRangeTests`, `RecurringNumericGrammarTests`,
  `RecurringRNRequiredFieldsTests`, `RecurringReasonUpgradeTests`,
  `RecurringLegacyRegressionTests`.
- **Journal, settlement and replay safety:** `RecurringJournalValidationTests`,
  `RecurringJournalMigrationRaceTests`, `RecurringPolicyLedgerTests`,
  `RecurringSettlementAdmissionTests`, `RecurringSettlementDurabilityTests`,
  `RecurringSettlementRepeatTests`, `RecurringSettlementRollbackTests`,
  `RecurringOverrideSettlementTests`, `RecurringReapprovalTests`,
  `RecurringWriteFailureTests`.
- **Executor, triggers and lifecycle:** `RecurringExecutorTests`,
  `RecurringMoneyPathTests`, `RecurringForegroundRunnerTests`,
  `RecurringWakeHandoffTests`, `RecurringBackgroundRegressionTests`,
  `RecurringAdmissionRaceTests`, `RecurringReadAdmissionTests`,
  `RecurringProtectedReadRaceTests`, `RecurringReservationTests`,
  `RecurringAutomationAuthorityTests`, `RecurringRound3RegressionTests`,
  `RecurringOnboardingTests`.
- **Localization of stable reason codes:** `RecurringLocalizationTests`.

Crash boundaries and races are covered by deterministic persistence, controller
and session tests. Real power loss, external LNURL/BOLT12 providers, physical
APNs/Expo delivery and 24-hour reminder delivery are not tested here.

## Fixtures

The shared fixtures are `apps/fixtures/recurring-*.json`, also read by Android.
The calendar, execution-policy, zone-change and storage fixtures came from RN's
unmodified recurring code; they are frozen from the React Native app and edited by hand; keep both platforms' tests passing.

## Running the deterministic suites

Generate the project and use a dedicated simulator (see [../README.md](../README.md)):

```sh
cd apps/ios && xcodegen generate
xcodebuild -project Noah.xcodeproj -scheme Noah-Regtest \
  -destination "platform=iOS Simulator,id=$UDID" \
  -parallel-testing-enabled NO \
  -only-testing:NoahTests/RecurringExecutorTests test
```

Repeat `-only-testing:NoahTests/<Suite>` for each suite you want, or use
`-only-testing:NoahTests` for everything.

## Contract and safety

`RecurringStore` reads and writes RN's `noah-wallet-storage` MMKV instance under
the `recurring-payment-storage` key, in the version-0 Zustand envelope. Unknown
envelope, state and schedule fields survive writes. Unreadable, invalid or
future-version envelopes stop execution and keep their bytes. Unsupported rows
stay visible, stopped and cancellable, with their original JSON preserved.

Spending approval is bound to the wallet's fingerprint and network **and** a
local instance UUID that is excluded from backup. A restore, even of the same
seed, gets a new instance and cannot inherit the old approval: old schedules
stay visible and cancellable but cannot run. A normal RN upgrade binds to the
existing wallet without changing its schedules.

Push, foreground and manual triggers share one executor. It pays through the
same Send controller and wallet session as manual Send, under an exclusive Send
reservation. An atomic, fsynced occurrence journal is written before the MMKV
in-flight marker, which is written before Send's journal and submission. A
marker without a receipt stops on restart with no automatic retry. A consumed
occurrence stays blocked even if MMKV rolls back. Just before the SDK call, the
executor re-reads the policy, marker, wallet identity and lifecycle state.
Ambiguous outcomes lock manual Send too. Resuming after one goes through Send's
destructive double-payment warning, skips past-due occurrences and is audited.

## RN parity and deliberate native differences

- Destinations: reusable Ark addresses, Lightning addresses/LNURL and BOLT12
  offers. BOLT11 and onchain destinations are rejected, as in RN.
- Only the latest due occurrence pays; missed ones are recorded as skipped.
  Calendar math follows RN (local Gregorian calendar, JavaScript's DST rules,
  month day kept without drift).
- Native stops immediately on an interrupted occurrence; RN waits ten minutes.
  Native also stops schedules beyond RN's 5,000-occurrence scan bound.
- Only proven pre-submission failures retry automatically, with RN's backoff.
  Unknown outcomes need the audited override.
- Editing starts a new, explicitly approved policy revision; RN offers only
  create, pause/resume and cancel. Native date pickers replace RN's text inputs.
- Server wake sync sends only opaque schedule IDs and due times, never amounts
  or recipients. iOS follows RN's server wake, activation and one-minute
  foreground checks; RN's periodic WorkManager task is Android-only. Local
  reminder and result notifications are advisory and never block payments.
