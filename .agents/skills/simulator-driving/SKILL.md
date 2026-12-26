---
name: simulator-driving
description: Drive the Noah iOS simulator and Android emulator fast with agent-device. Use whenever a task needs to navigate the native app, reach a screen, check a UI change, take screenshots, or onboard a fresh wallet. Covers the open/snapshot/press loop, batching, the one-call onboarding replay, and reaching states without tapping.
---

# Driving the simulators

The device tooling is sub-second. What makes UI checks slow is the loop around it: one model turn per tap, a screenshot after every step, fixed sleeps, and onboarding by hand. Measured on the iOS simulator: `snapshot -i` 0.4 s, `press` 0.1 to 0.9 s, `press --settle` about 2 s, a four-step `batch` 2 s.

## Getting the CLI

In T3 Code, always call `device_list` first (never guess or reuse stale UDIDs), then call `device_open` and run the `agent-device` path it returns. It is bound to one device and session, so pass no `--platform`, `--udid` or `--session`. Elsewhere, `npx agent-device` with `--platform ios --udid <udid>` or `--platform android --serial <serial>`.

## The loop

1. `open com.noahwallet.regtest --foreground` once. It returns the first snapshot.
2. Act on refs or selectors from that snapshot. Chain confident steps with `&&`, or put them in one `batch`:

   ```sh
   agent-device press 'label="Receive"' && agent-device press 'id="receive-amount-button"' --settle
   agent-device batch --steps '[{"command":"press","input":{"target":{"kind":"selector","selector":"label=\"Receive\""}}},{"command":"snapshot","input":{"interactiveOnly":true}}]'
   ```

3. Verify with `wait text "..."`, `wait 'id="..."'`, or `snapshot --diff`. A screenshot is not verification.
4. Screenshot only when the question is visual. `agent-device screenshot <path>` saves 1x, which is cheaper to read than `device_screenshot`.

Rules that save turns:

- Never `sleep`. Use `wait text` or `wait <selector>` with a timeout.
- Cap settle: `--settle --timeout 2000`. Home never settles while the wallet syncs, so `--settle` there waits the full 10 s.
- Refs go stale after any mutation. Prefer `id=`/`label=` selectors for chains; re-snapshot only when the diff lacks the next target.
- Both apps carry the same accessibility IDs for the same control. The Android Maestro README lists them. The tab bar has none: use `label="Home"`, `"Receive"`, `"Send"`, `"Activity"`.
- For a visual pass over several screens, `record start --scope device <path>` then `record stop` and `record contact-sheet <video>` gives one image for the flow.

## Simulator runtimes, iOS interaction & iPhone Duo quirks

- **iOS 27.1 runtime is iPhone Duo-only** on Xcode 27.1 hosts: `xcrun simctl create` for a plain iPhone (e.g. `iPhone-17`) on `com.apple.CoreSimulator.SimRuntime.iOS-27-1` fails with `SimError code=403: Incompatible device`. Always create plain iPhones and iPads on `com.apple.CoreSimulator.SimRuntime.iOS-27-0`; reserve `iOS-27-1` for the iPhone Duo.
- **Never run `xcodebuild test` / `just ios-native-test` on a simulator touched by `device_open`:** `agent-device`'s XCTest runner stays attached even after `device_close`, causing unit tests on that same simulator to hang at 0% CPU and trigger `simctl diagnose`. Use a separate simulator for `NoahTests`.
- **Locale pollution:** switching the app's language in a simulator mutates shared `UserDefaults` and breaks English-sensitive unit tests until switched back to English.
- **SwiftUI `PasteButton` & clipboard:** on iOS 27 simulators, `xcrun simctl pbcopy` leaves the pasteboard invisible to `PasteButton` (button stays disabled). Use `agent-device clipboard write "<text>"` instead, then tap Paste. On Android, `agent-device clipboard read` returns `UNSUPPORTED_OPERATION`.
- **Hold to Send:** trigger with a sustained press: `agent-device press <target> --hold-ms 3000` (or `click @ref --hold-ms 3000`), then verify the confirmation/result screen.
- **iPhone Duo folding & screenshots:** run `agent-device open com.noahwallet.regtest` *before* `agent-device fold open|closed`. On an open iPhone Duo, `agent-device screenshot` and `record --scope device` capture the unlit dark outer panel — use T3's `device_screenshot` tool (or `xcrun simctl io <udid> screenshot --display=3`) to capture the lit inner display.
- **XCTest shot hosts:** `agent-device` taps do not reach the app while it runs as an XCTest shot host (`*ShotTests`); drive a normal build for interactive checks or encode state in the shot fixture.
- **Physical USB phones:** real phones hold live Mainnet/Signet wallets — touch only `com.noahwallet.regtest` (`adb install -r`), never uninstall or wipe other variants. On a USB Android phone, build with `-PnoahRegtestHost=127.0.0.1` and run `adb reverse tcp:<port> tcp:<port>` for `3000`, `3535`, and `18443` (default `10.0.2.2` works only on emulators).
- **PR proof media:** attach screenshots and short motion recordings directly to the PR with `gh pr create|edit|comment --attach <file>` — **never commit proof images, videos, or ad-hoc Maestro flows to git**.

## Onboarding in one call

A fresh install needs a wallet. Do not tap through onboarding. Replay the Maestro subflow through agent-device; it works on both platforms and needs no Maestro install:

```sh
agent-device replay apps/maestro/subflows/create-wallet.yml --maestro
```

It clears the app's state first, so run it only on a disposable simulator or emulator. It ends on Home with `home-balance` visible. Measured 2026-11-08: 34 s on an iPhone 17 Pro simulator, 13 s on a Pixel 7 emulator with animations off. The regtest stack must be up (`just up`). An Android APK built with `-PnoahRegtestHost=127.0.0.1` (for a physical device) fails creation on an emulator with `Connection refused` to bitcoind; either rebuild with the default host or run `adb reverse tcp:<port> tcp:<port>` for 3000, 3535 and 18443. `apps/maestro/subflows/fund-wallet.yml` goes on to copy a 10,000 sat payment request to the clipboard.

## Reaching a state without tapping

- Deep links: `agent-device open com.noahwallet.regtest 'bitcoin:...?amount=...'` lands on Send review. `apps/maestro/` shows the forms in use.
- Funding and payments, only when the task needs them: `apps/maestro/subflows/fund-wallet.yml` onboards and copies a 10,000 sat request, `scripts/test-maestro-native.sh` shows how the invoice is paid from LND, and `apps/maestro/funded/ark-send.yml` sends 5,000 sats to an `ARK` address through a deep link. From the stack side, `just bark send <ark-address> "5000 sats"` and `just send-to <bitcoin-address> 0.01` need no UI; the `ark-regtest-controller` skill covers those recipes. A single stitched fund-and-pay command is a follow-up once a regtest launch hook makes the wallet's addresses known in advance.

## Keep devices warm without leaking RAM

The first agent-device call on a simulator builds an XCTest runner and takes minutes, so reusing one booted simulator across back-to-back UI checks is faster than rebooting per step. However, forgotten emulators and extra simulators quickly exhaust a 24 GB host (a long-lived Android emulator can grow to 5–10 GB RAM, and two booted iOS simulators add ~3–4 GB across hundreds of processes):

- **Reuse one shared device per platform** (e.g. `Noah iPhone 17` and a single Android AVD) instead of creating per-branch or per-feature simulators/AVDs.
- **Bound emulator resources** when launching an AVD locally: `-memory 2048 -cores 2 -no-snapshot-save -no-audio -no-boot-anim`.
- **Never keep multiple Android emulators or multiple iOS simulators booted concurrently** on a 24 GB machine. Shut down idle emulators (`adb -s <serial> emu kill`) and extra simulators (`xcrun simctl shutdown <udid>`) when switching away from UI work.
- Run iOS and Android checks in parallel sub-agents only with one booted device per platform, each with its own `device_open`.
