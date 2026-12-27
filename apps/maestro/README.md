# Native UI flows (Android)

The flows are Maestro YAML, replayed by [agent-device](https://github.com/callstack/agent-device) (`agent-device replay --maestro`). Maestro itself isn't needed. `package.json` pins agent-device to 0.21.48, the last release with Maestro replay built in; 0.22 moved it to a plugin.

These flows target **only** `com.noahwallet.regtest`, installed from `apps/android`, on one phone profile. They clear the app's data. Use a dedicated, disposable emulator, never a personal wallet or a physical device.

## Flows

Every PR that touches the native Android paths (see `.github/workflows/native-android.yml`) runs both groups in one CI job (`all`), on one emulator, regtest stack and wallet: onboarding and receive, then the funded send, then delete and restore. CI installs the R8-minified regtest release, debug-signed (`CI_DEBUG_SIGNING=true ./gradlew :app:assembleRegtestRelease`), so a missing keep rule fails the PR instead of crashing release builds. Each run creates **one wallet** and reuses it, so its flows run in order and can't be split across shards.

| Flow | Group | Covers | Time |
| --- | --- | --- | --- |
| `smoke/onboard-and-receive.yml` | `smoke` | Create → Beta → skip Name and Email → Notifications → Android's battery step → Done → Home; Receive, Ways to pay you, copy the Ark address | 18–24 s |
| `smoke/amountless-request.yml` | `smoke` | A `bitcoin:` link without an amount opens the payment sheet on its amount field; the same request through `noahwallet:` opens Send on the keypad with the recipient set | 1 s |
| `smoke/delete-wallet.yml` | `smoke` | Settings → Delete wallet, typed confirmation, back to Welcome | 8–12 s |
| `smoke/restore-validation.yml` | `smoke` | Restore: twelve valid words with a bad checksum are rejected | 7–12 s |
| `subflows/fund-wallet.yml` (setup, run by the script) | — | Create the wallet as above; Receive → Add amount 10,000 → copy the payment request | 27 s, or 9–13 s on an existing wallet |
| `funded/ark-send.yml` | `funded` | A `noahwallet:bitcoin:?ark=…&amount=` link opens the review at ₿5,000 via Ark; hold to send; success; the payment in Activity | 13–15 s |

Times are from the local runs below. The whole suite, with the APK install, takes 62–81 s.

`scripts/test-maestro-native.sh` lists the flows in order and replays them in one agent-device session, so each flow starts where the last one left the app. Add a new smoke flow to its list. A failed flow prints the elements on screen and saves `failure.png`.

The funded group is three steps in `scripts/test-maestro-native.sh`: `fund-wallet.yml`; the script reads the request from the emulator clipboard and pays its `lightning=` invoice from LND (`just lncli payinvoice`, no blocks mined); then `funded/` runs with the request's Ark address as `ARK`. The send goes to the wallet's own Ark address, which is valid on any stack. Fixed and amountless requests use BIP-173's regtest vector `bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080`, never paid.

## Speed

- **One wallet per run** and onboarding once; no `clearState` after the first flow.
- **Deep links** (`openLink: noahwallet:bitcoin:…`) start Send at the state a flow needs. A bare `bitcoin:` link opens the payment sheet instead.
- **No sleeps.** Only element waits, at most 30 s (a Lightning or Ark round trip).
- **No animations.** The script sets the emulator's animation scales to 0, which also gives the app's reduced-motion path. It turns Wi-Fi off too: the emulator's Wi-Fi reconnected mid-send once locally, which left the payment's outcome uncertain; mobile data reaches the stack the same way.
- Flows move faster than Android's "copied" overlay, which covers the tab bar for about 6 s after a copy. Dismiss it before tapping there.

## Running locally

Prerequisites: the Android SDK and the repository's `android-ci` Nix shell, which provides Node, Bun, `grpcurl`, `jq` and `just`. `just install` installs agent-device. If Maestro ever ran on the emulator, stop its driver first (`adb -s <serial> shell am force-stop dev.mobile.maestro`): Android allows one UI Automator connection at a time. CI doesn't use Nix; it installs the same tools directly. The funded group also needs a regtest stack whose LND has a channel to CLN. The script never starts, stops or mines the stack.

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
"$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd \
  --name noah-maestro-phone --package 'system-images;android-35;google_apis;arm64-v8a' --device pixel_7
"$ANDROID_HOME/emulator/emulator" -avd noah-maestro-phone -port 5592 \
  -no-snapshot -no-window -grpc 8592 -grpc-use-token &
adb -s emulator-5592 emu avd name   # confirm it's yours

nix develop --command sh -c 'cd apps/android && ./gradlew :app:assembleRegtestDebug'
apk=apps/android/app/build/outputs/apk/regtest/debug/app-regtest-debug.apk
nix develop .#android-ci --command scripts/test-maestro-native.sh android "$apk" emulator-5592 smoke
MAESTRO_EMULATOR_GRPC_PORT=8592 nix develop .#android-ci --command \
  scripts/test-maestro-native.sh android "$apk" emulator-5592 funded
```

The suite is `smoke`, `funded` or `all`. Logs (agent-device, logcat and the failure screenshot) go to `MAESTRO_DEBUG_OUTPUT`, or the system temporary directory.

For a second stack on other ports, build with its endpoints, as the `noah-bark08` stack needs (from the emulator the host is `10.0.2.2`): `-PnoahRegtestServerURL=http://10.0.2.2:13000 -PnoahRegtestArkURL=http://10.0.2.2:13535 -PnoahRegtestBitcoindURL=http://10.0.2.2:28443`, and point the script at that stack's LND with `MAESTRO_LNCLI="docker exec noah-bark08-lnd-1 lncli --network=regtest"`.

captaind pays Lightning receives from a pool of ten 10,000-sat VTXOs and refills it only once a block confirms its issue. A fresh CI stack funds one wallet per run. Many local funded runs without a block end in "vtxo pool is empty" in logcat and LND reporting the payment FAILED; mine one block.

When you're done, shut the emulator down (`adb -s emulator-5592 emu kill`), delete the AVD (`avdmanager delete avd --name noah-maestro-phone`) and your output. Leave other devices and the stack alone.

## Test IDs

Flows select by ID except the tab bar (Home, Receive, Send, Activity), which has none. The IDs match iOS wherever iOS has the same control. Added for these flows:

| Android source | IDs |
| --- | --- |
| `ui/onboarding/WelcomeStep.kt` | `onboarding-create`, `onboarding-restore`, `onboarding-beta-confirm` |
| `ui/onboarding/NameStep.kt` | `onboarding-name-skip`, `onboarding-name-continue`, `lightning-username-input` |
| `ui/onboarding/EmailStep.kt` | `onboarding-email-skip`, `onboarding-email-send`, `email-address-input`, `verification-code-input` (shared with Settings → Email) |
| `ui/onboarding/NotificationsStep.kt` | `notifications-enable`, or `notifications-open-settings` once denied (shared with the launch gate) |
| `ui/onboarding/DoneStep.kt` | `onboarding-open-wallet` |
| `ui/launch/PlatformScreens.kt` | `battery-skip` (Android only) |
| `ui/RecoveryWordField.kt` | `restore-word-1…24`: the cells are platform `EditText`s, so the ID is set on their accessibility node; Compose's `testTag` doesn't reach UI Automator |
| `ui/send/SendContent.kt` | `send-success` on a sent result's title, `send-title` otherwise |

## Local verification (2026-12-23)

Android API 36 Google APIs arm64 emulator (`pixel_7_pro`, 2 GB, port 5592), regtest debug build, agent-device 0.21.48, `all` suite through the script. The machine was shared with other heavy builds (load average 13–50), so times vary.

| Flow | Run 1 | Run 2 | Run 3 |
| --- | --- | --- | --- |
| `onboard-and-receive` | 24 s | 19 s | 18 s |
| `amountless-request` | 1 s | 1 s | 0.4 s |
| `fund-wallet` (setup) | 13 s | 10 s | 9 s |
| `funded/ark-send` | 13 s | 14 s | 13 s |
| `delete-wallet` | 12 s | 8 s | 11 s |
| `restore-validation` | 12 s | 7 s | 12 s |
| **suite (wall)** | **81 s** | **62 s** | **68 s** |

With Maestro 2.11.0 (2026-10-25) the smoke group alone took 79–83 s and the funded group 80–84 s.

The review reached by a deep link sometimes already had its quote (Hold to send) and sometimes showed Next first; `ark-send` handles both, and both happened in these runs.
