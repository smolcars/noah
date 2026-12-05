# Native restore checks

Use a disposable simulator and an already-running regtest server with S3 configured (the examples use port 3100). Do not restart shared containers. These checks fund a throwaway wallet; never run the opt-in checkpoints against a wallet you need.

Start with a fresh simulator or reset its Keychain before creating the reference wallet. Reusing a simulator after manually deleting only its seed can leave a server token for a previous test wallet. Do not reset the Keychain between the reference backup and the stored-seed restore.

## Unit and integration suites

Build and run with your own DerivedData and simulator:

```sh
xcodegen generate --spec apps/ios/project.yml
TEST_RUNNER_NOAH_REGTEST_SERVER_URL=http://127.0.0.1:3100 \
TEST_RUNNER_NOAH_BACKUP_IT=1 xcodebuild -project apps/ios/Noah.xcodeproj \
  -scheme Noah-Regtest -destination "platform=iOS Simulator,id=$NOAH_TEST_UDID" \
  -derivedDataPath apps/ios/build/DerivedData -parallel-testing-enabled NO test
```

`RecoveryPhraseInputTests`, `RestoreCompletionTests`, and `RestoreIssueTests` cover normalization, whole-phrase paste, excess/missing words, the bundled suggestions, BIP39 checksum validation, completion ordering, legacy outcomes, cleanup failures and safe error copy. `RestoreSettingsRecoveryTests` covers restore settlement when settings can't be written. `TEST_RUNNER_NOAH_BACKUP_IT=1` enables the S3 backup round trip.

## Process-death recovery checks

`apps/ios/RestoreTests/settings-restore-faults.sh` stages each restore-settings boundary, terminates the test host there, and checks recovery in a fresh process while preference writes are still denied. It drives `RestoreSettingsRecoveryTests/processDeathRestoreWithFailedSettings()`, which runs only while the script's control file exists.

Run `build-for-testing` first, because the script uses the generated `.xctestrun`:

```sh
xcodebuild -project apps/ios/Noah.xcodeproj -scheme Noah-Regtest \
  -destination "platform=iOS Simulator,id=$NOAH_TEST_UDID" \
  -derivedDataPath <your-derived-data> -parallel-testing-enabled NO build-for-testing
apps/ios/RestoreTests/settings-restore-faults.sh "$NOAH_TEST_UDID" <your-derived-data>
```

It prints `<step>: process terminated, fresh-process recovery passed` for each checkpoint and stops at the first failure. These use isolated seed and database fixtures, not a funded restore. When filtering individual tests, keep the trailing `()` (or the Swift Testing parameter signature).
