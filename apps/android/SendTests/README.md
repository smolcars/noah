# Android Send tests

Send's JVM tests run in `:app:testRegtestDebugUnitTest`.
Emergency exits, boarding and VTXOs are in [ExitTests](../ExitTests/README.md); iOS's
counterpart is [apps/ios/SendTests](../../ios/SendTests/README.md).

## What's covered

- JVM (`com.noahwallet.send`): parsing and composing (`SendFixtureTest`,
  `SendAmountTest`, `SendAmountErrorTest`, `SendDestinationNativeTest`, `SendOfferTest`,
  `SendLnurlTest`, `SendRecipientTest`, `SendPasteTest`, `SendScannerTest`); submission
  safety and recovery (`SendSafetyTest`, `SendPreparedTest`, `SendDiscardTest`,
  `SendConflictTest`, `SendLightningTest`, `SendLightningRetryTest`, `SendOffboardTest`,
  `SendChainStatusTest`, `SendMovementIdentityTest`, `SendJournalOwnershipTest`,
  `SendOverrideAuditTest`, `SendUnresolvedOverrideTest`, `SendRefreshTest`,
  `SendLoadingTest`); the success receipt (`SendSuccessDetailsTest`).
- Instrumented, always on: `SendJournalDeviceTest` (fsynced, versioned journal across a
  fresh reader; legacy files stay untrusted).

`SendFixtureTest` reads the shared `send-flow.json`, `send-utils.json`,
`onchain-send.json` and `lightning-invoice.json` straight from
[apps/fixtures](../../fixtures/README.md) (the JVM resource set includes that folder).
They come from RN's implementations; see [iOS](../../ios/SendTests/README.md#whats-covered)
for the generator. Some invoices in `send-utils.json` are decoder-only, with invalid
signatures: never submit them.

## Running

From the repository root:

```sh
nix develop --command sh -c 'cd apps/android && ./gradlew :app:testRegtestDebugUnitTest :app:assembleRegtestDebug'
```

Add `--tests 'com.noahwallet.send.*'` to run only Send. Reports are in
`apps/android/app/build/reports/tests/testRegtestDebugUnitTest/`.

`nix develop --command sh apps/android/scripts/check-regtest-endpoints.sh`
checks how regtest endpoint Gradle properties are validated.
