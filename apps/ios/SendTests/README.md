# iOS Send tests

Send's unit tests run with the rest of `NoahTests`. Emergency exits, boarding
and VTXOs are in [ExitTests](../ExitTests/README.md); Android's counterpart is
[apps/android/SendTests](../../android/SendTests/README.md).

## What's covered

- Parsing and composing: `SendFixtureTests`, `SendAmountTests`, `SendDestinationNativeTests`,
  `SendOfferTests`, `SendLnurlClientTests`, `SendSuggestionQueryTests`, `PaymentLinkTests`,
  `PaymentLinkLifecycleTests`.
- Submission safety and recovery: `SendSafetyTests`, `SendPaymentTests`, `SendPreparedTests`,
  `SendDiscardTests`, `SendRecipientSafetyTests`, `SendLnurlSafetyTests`,
  `SendLightningSafetyTests`, `SendLightningRetryTests`, `SendReceiptRestartTests`,
  `SendJournalMigrationTests`, `SendOverrideAuditTests`, `SendOffboardReceiptTests`,
  `SendMovementIdentityTests`, `SendWalletIdentityTests`, `SendCheckpointAdoptionTests`,
  `SendRoundSevenTests`, `ChainTransactionStatusTests`.
- Presentation: `SendMotionTests`, `SendSuccessDetailsTests`, `SendRepeatParityTests`,
  `PaymentParityTests`.

`SendFixtureTests` reads `send-flow.json`, `send-utils.json`, `onchain-send.json` and
`lightning-invoice.json` from [apps/fixtures](../../fixtures/README.md). They come from RN's
own implementations and are frozen from the React Native app and edited by hand; keep both platforms' tests passing.

Some invoices in `send-utils.json` have altered headers for decoder tests. Their
signatures are invalid: never submit them as payments.

## Running

Use your own simulator and DerivedData, never another developer's device:

```sh
cd apps/ios
xcodegen generate
xcodebuild -project Noah.xcodeproj -scheme Noah-Regtest \
  -destination "platform=iOS Simulator,id=$SIMULATOR" \
  -derivedDataPath /private/tmp/noah-send-dd -parallel-testing-enabled NO \
  CODE_SIGN_IDENTITY=- test
```

- Keep simulator signing on. `CODE_SIGNING_ALLOWED=NO` drops the Keychain entitlements,
  and the Keychain tests then fail.
- `-only-testing:NoahTests/SendSafetyTests` runs one suite. A single Swift Testing
  function needs its trailing `()`, quoted.
- Add `-resultBundlePath <path>.xcresult`, then read the counts with
  `xcrun xcresulttool get test-results summary --path <path>.xcresult`.

Tests that open a real bark wallet skip when the regtest bitcoind isn't reachable;
`NOAH_REGTEST_LIVE=0` always skips them and `=1` always runs them.
