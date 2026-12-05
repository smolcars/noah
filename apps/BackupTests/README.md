# Native backup acceptance

Opt-in harness for funded native ↔ native backups. Needs an **already running,
initialized** regtest stack and never starts, stops, recreates or resets Docker
services. Bitcoin mining advances the shared regtest chain.

## Funded native ↔ native backups

`FundedCrossPlatformBackupTests` (Swift) and `FundedCrossPlatformBackupTest` (Kotlin
instrumentation) exercise production wallet creation, receive/claim, sync, encrypted
local export, restore transaction, SDK validation/reopen and Ark send. Each source
receives 10,000 confirmed on-chain sats through `just bcli` and two Lightning payments
through `just lncli payinvoice --force --json` (the server uses CLN, so LND pays). The
other platform restores the unchanged encrypted file; every balance row, fingerprint,
movement count and projected history row must match after sync. Each restored wallet
then sends 1,000 Ark sats to a fresh Bark address through the app's send service.
Only the backup listing/download server is a fixture; no SDK, crypto, archive or
restore code is mocked.

Prerequisites: an Apple Silicon Mac with Xcode, XcodeGen and the host Android SDK
(`~/Library/Android/sdk`, API 35 Google APIs ARM64 image). Run from the repository root:

```sh
nix develop --command python3 apps/BackupTests/run.py
```

The runner creates its own uniquely named iPhone 17 simulator and AVD (console port
5618, refusing an occupied port), uses private DerivedData, and on exit checks device
identity, shuts down and deletes only its devices and build artifacts. Missing required
containers fail preflight. When LND has less than 80,000 sats of local channel balance,
it pays a fresh LND invoice from CLN over the existing channel so it can be rerun.

Phrases and encrypted exports travel only over loopback (Android uses an adb reverse
tunnel), stay in host memory, and are never written to evidence or printed. Public
JSON evidence goes to `/private/tmp/noah-funded-backup-evidence.json` (override with
`--evidence PATH`). Check the comparison logic without devices:

```sh
python3 apps/BackupTests/run.py --self-test
```

Do not rerun an individual spend after an uncertain outcome; inspect its movement and
the Bark receiver first. A full runner invocation always creates new wallets.
