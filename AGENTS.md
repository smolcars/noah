# AGENTS.md

## Purpose

This document is the source of truth for autonomous agents working in the Noah monorepo.
It is intentionally operational: where code lives, how the runtime behaves, and how to make safe changes that pass CI.

## Project summary

- Noah is a self-custodial Bitcoin wallet for Ark (L2).
- It ships as two native apps with the same features, plus a Rust server:
  - `apps/ios/`: Swift 6 + SwiftUI app and widget.
  - `apps/android/`: Kotlin + Jetpack Compose app and widgets.
  - `server/`: Rust Axum backend.
- The previous React Native app has been removed from the tree; its last copy is at tag `v1.0.2`. Comments in the native code that cite `client/...` paths refer to it.

## Monorepo map

- Root
  - `justfile`: primary dev command surface.
  - `flake.nix`: Nix development environments (JDK 17, Android SDK, SwiftFormat/SwiftLint, ktlint/detekt).
  - `Cargo.toml`: workspace root (member: `server`).
  - `package.json`: Bun dependencies for repository scripts and translation tooling.
  - `api/openapi.json`: the server's exported API contract; both apps' clients are generated from it.
  - `.github/workflows/`: CI/CD pipelines (`native-*.yml` for the apps, `server*.yml` and `mainnet-railway-deploy.yml` for the server).
  - `SECURITY.md`: vulnerability reporting.
- iOS (`apps/ios/`)
  - `project.yml`: XcodeGen spec. `Noah.xcodeproj` is generated and not committed (only its `Package.resolved` is).
  - `Config/{Mainnet,Signet,Regtest}.xcconfig`: per-variant bundle IDs, app groups, display name, Sentry DSN.
  - `Noah/App/`: app entry (`NoahApp.swift`, `AppDelegate.swift`, `AppModel.swift`, `AppVariant.swift`).
  - `Noah/Features/`: screens by area (`Shell/RootView.swift`, `Home`, `Send`, `Receive`, `History`, `Onchain`, `Recurring`, `Settings`, `Onboarding`, `BtcMap`, `QRHub`, `Push`).
  - `Noah/Services/`: `Wallet` (`WalletSession`), `Server` (`ServerClient`, auth, registration), `Push`, `Background`, `Backup`, `Storage`, `Launch`, `Logging`, `AppIntents`, plus `AppServices.swift`.
  - `Noah/API/Generated/`: generated server client (don't hand-edit).
  - `Noah/DesignSystem/`, `Noah/Localization/`, `Noah/Resources/` (`Localizable.xcstrings`, entitlements, privacy manifest).
  - `NoahWidget/`: widget extension. `NoahTests/`: unit tests. `*Tests/` directories: device, live-stack and upgrade suites with their own READMEs.
- Android (`apps/android/`)
  - `app/build.gradle.kts`: flavors `mainnet`, `signet`, `regtest`; version name/code; signing.
  - `app/src/main/java/com/noahwallet/`: `MainActivity.kt`, `NoahApplication.kt`, `ui/` (screens), `services/` (`wallet/WalletSession.kt`, `server/`, `push/`, `background/`, `backup/`, `storage/`, `launch/`, `logging/`, `AppServices.kt`), and feature packages (`send`, `history`, `onchain`, `recurring`, `btcmap`, `widgets`).
  - `app/src/main/java/com/noahwallet/api/generated/`: generated server client (don't hand-edit).
  - `gradle/libs.versions.toml` and `gradle/verification-metadata.xml`: pinned, checksum-verified dependencies.
  - `*Tests/` directories: device and live-stack suites with their own READMEs.
- Shared app assets (`apps/`)
  - `apps/fixtures/`: JSON cases both platforms' tests load, so shared behavior stays identical.
  - `apps/maestro/`: Maestro UI flows run against both apps.
  - `apps/i18n/` and `apps/tools/translations.mjs`: English source copy and translations.
- Server
  - `server/src/main.rs`: app bootstrap, dependencies, routers, middleware, cron.
  - `server/src/routes/public_api_v0.rs`: public + semi-public API handlers.
  - `server/src/routes/gated_api_v0.rs`: authenticated/gated handlers.
  - `server/src/routes/app_middleware.rs`: auth/user/email middleware.
  - `server/src/db/`: database repository layer.
  - `server/src/cache/`: Redis-backed stores (k1, invoice, email verification, maintenance).
  - `server/src/types.rs`: shared API payloads and enums.
  - `server/src/openapi.rs`: OpenAPI export.
  - `server/src/tests/`: integration-style endpoint/repository tests.
  - `server/migrations/`: SQL migrations.
- Other: `scripts/` (regtest stack, release tooling), `.railway/` (deployments), `docs/` (design and operations notes; native release runbook in `docs/native-rewrite/RELEASING.md`).

## Tech stack

### iOS

- Swift 6 with warnings as errors, SwiftUI, iOS 18 deployment target, Xcode 27+.
- XcodeGen generates the project; Swift Package Manager pins dependencies with `exactVersion` in `project.yml`.
- Wallet SDK: bark-bolt-ffi. Other packages: Sentry, MapLibre, MMKV, ZIPFoundation, swift-openapi-runtime.
- Lint/format: SwiftFormat and SwiftLint (`--strict`).

### Android

- Kotlin, Jetpack Compose, Navigation 3, Gradle with strict dependency verification (`gradle/verification-metadata.xml`), JDK 17 (unit tests run on JDK 21 via `JAVA21_HOME` for Robolectric's Android 16), compile/target SDK 37, min SDK 24.
- Wallet SDK: `bark-bolt-ffi` (`io.github.niteshbalusu11:bark-bolt-ffi-android`). `bark-bolt-ffi` is Noah's wrapper crate with its own version line distinct from upstream `bark` (for example, FFI `0.14.0` wraps Bark `0.9.3`), and `bark-bolt-ffi-android` is published **only via GitHub Releases (Noah's Ivy repo), not Maven Central**.
- **SQLite `STRICT` tables (Android 7–13 / API ≤33):** Android's framework `android.database.sqlite.SQLiteDatabase` cannot read Bark's BDK `STRICT` tables on API ≤33. Always read wallet SQLite databases through bundled `androidx.sqlite` (`BundledSQLiteDriver`), never framework SQLite.
- Server client generated with Fabrikt (`just generate-api-android`).
- Lint/format: ktlint and detekt (all rules, `Config/detekt/detekt.yml`).

### Server

- Rust (edition 2024) + Axum.
- DB: Postgres (sqlx).
- Cache/state: Redis/Dragonfly (deadpool-redis).
- Push: direct APNs and FCM ([docs/direct_push.md](docs/direct_push.md)), Expo for apps that have not updated, and UnifiedPush endpoint POST.
- Jobs: `tokio-cron-scheduler`.
- Storage/Email: AWS S3 + SES.
- Errors: `anyhow` + typed `ApiError` for HTTP responses.

## Runbook

### Setup

- Enter the Nix shell (recommended): `direnv allow` or `nix develop`.
- Install Bun dependencies for scripts and translations: `just install`.
- iOS also needs Xcode 27+ and XcodeGen (`brew install xcodegen`).

### Mobile app execution policy for autonomous agents

- Feel free to run simulator/emulator commands.
- Drive the simulator or emulator with agent-device as described in `.agents/skills/simulator-driving/SKILL.md` (also linked from `.claude/skills/`): batch taps, verify with waits or snapshot diffs, and onboard a fresh wallet with one Maestro replay instead of tapping through it.
- If the Nix shell is available, run commands inside it.
- Prefer the `just` recipes over raw `xcodebuild` / `./gradlew` for local builds and tests:
  - iOS: `just ios-native-generate` (resolves `xcodegen` from `PATH` or `/opt/homebrew/bin` automatically inside `nix develop`) after changing `project.yml`, then `just ios-native-build <Variant> [xcodebuild args...]` and `just ios-native-test <Variant> [Simulator] [xcodebuild args...]` (e.g. `NOAH_REGTEST_LIVE=0 nix develop --command just ios-native-test Regtest "iPhone 17" -only-testing:NoahTests/BitcoinAmountTests`). The recipes reuse shared SwiftPM and Xcode compilation caches under `~/.cache/noah/ios` and run `xcodegen --use-cache`. Set `NOAH_REGTEST_LIVE=0` to skip live regtest probes.
  - Simulator runtimes & collisions: on Xcode 27.1 hosts, `iOS-27-1` supports **only the iPhone Duo** (create plain iPhones on `iOS-27-0` to avoid `SimError code=403: Incompatible device`). Never run `xcodebuild test` / `just ios-native-test` on a simulator touched by `device_open` (its XCTest runner stays attached and hangs unit tests); use a separate simulator. See `.agents/skills/simulator-driving/SKILL.md` for `PasteButton` (`clipboard write`), `--hold-ms 3000`, open-Duo `device_screenshot`, and physical USB device rules (`-PnoahRegtestHost=127.0.0.1` + `adb reverse` for `3000`, `3535`, `18443`, touching only `com.noahwallet.regtest`).
  - Android: `just android-native-build <Variant> [gradle args...]`, `just android-native-install <Variant> [gradle args...]` (detects a single connected device's ABI automatically and falls back to universal when ambiguous), and `just android-native-test [gradle args...]` (e.g. `just android-native-test --tests com.noahwallet.services.BackupCryptoTest`).
- Default configs are already tuned for fast local runs even if you invoke `xcodebuild` or `./gradlew` directly:
  - iOS (`apps/ios/project.yml`): `Debug-*` configs default to `DEBUG_INFORMATION_FORMAT=dwarf`, `ONLY_ACTIVE_ARCH=YES`, and `COMPILATION_CACHE_ENABLE_CACHING=YES`, and test schemes set `NOAH_TEST_FSYNC=1` (`Release-*` keeps `dwarf-with-dsym` for Sentry archives; CLI `just` Debug recipes also pass `ENABLE_DEBUG_DYLIB=NO` without affecting Xcode SwiftUI Previews).
  - Android (`apps/android/app/build.gradle.kts`, `apps/android/gradle.properties`): `debug` builds default `ndk.abiFilters` to the host ABI (`arm64-v8a` on arm64, `x86_64` on x86_64; pass `-PnoahAbis=arm64-v8a,x86_64` for a universal debug APK; `release` keeps both ABIs), Gradle/Kotlin daemons cap heap/metaspace and exit after 10 min idle, and unit tests default `noahTestForks` to a third of host CPUs clamped to `2..4` with `1g` per fork (overridable via `-PnoahTestForks=N`).
- Use the Regtest variant against the local stack. Native builds share bundle/application IDs with the old React Native app, so installing one replaces it on that simulator or device.
- Rely on GitHub Actions for signed builds and releases.

### Server run commands

- Run server locally with live rebuild loop: `just server` (uses `bacon`).
- Build server: `just server-build`.
- Test server: `just server-test` or `just test`.

### Full local regtest stack

- Lightweight DB + Redis only (for `just server-test` / `cargo test`): `just up-server-deps`. Never start the full 11-container `just up` when you only need Postgres and Dragonfly.
- Bring up full 11-container Ark/Lightning infra (only when exercising mobile/regtest flows): `just up`.
- Lifecycle commands (`up`, `up-server-deps`, `stop`, `down`, `setup-everything`) enforce stack-owning checkout safety; run them from the checkout that started the stack or pass `NOAH_STACK_ANY_CHECKOUT=1` to take it over.
- Never run `just down`, `just create-bark-wallet`, or `git clean -x/-X` without explicit confirmation (the main checkout keeps gitignored `.env`, `AuthKey_*.p8`, and `fcm-service-account.json`, and `just down` wipes Docker volumes).
- Pay external simulator/app BOLT11 invoices with `just bark send` or LND (`just lncli payinvoice --force`), never `just cln pay` (CLN is `captaind`'s own node). See `.agents/skills/ark-regtest-controller/SKILL.md`.
- **Regtest vs Esplora blindspot:** regtest syncs via `bitcoind` with BDK's 25-address lookahead, whereas mainnet/signet use Esplora (revealed addresses only); a passing regtest restore does not rule out a mainnet/signet Esplora discovery bug.
- Full bootstrap: `just setup-everything`. Tear down (with confirmation): `just down`.
- Helpful wrappers: `just bcli`, `just bark`, `just aspd`, `just lncli`, `just cln`.

### Compute and multi-agent resource hygiene

- Avoid stacking heavy builds (`xcodebuild`, `./gradlew`, `cargo`) across concurrent agents/worktrees on a shared host. When sharing the machine with other active tasks, pass `NOAH_XCODE_JOBS=4` for iOS builds and `-PnoahTestForks=2` for Android unit tests.
- For lint-only runs, enter `nix develop .#native-lint` instead of the full `nix develop` shell, and avoid `--no-pure-eval` (it bypasses Nix's eval cache).
- Run `just stop-daemons` to reclaim idle Gradle/Kotlin daemon RAM after finishing Android work, and `just clean-builds` before retiring a worktree so per-worktree `apps/ios/build`, `apps/android/*/build`, and `target/` directories do not accumulate tens of gigabytes.
- Keep at most one iOS simulator and one Android emulator booted at a time on a 24 GB host (see `.agents/skills/simulator-driving/SKILL.md`).

### Quality checks

- Native lint: `just native-lint` (the pre-commit hook runs the same checks); fix formatting with `just native-format`.
- Native tests: `just ios-native-test Regtest` and `just android-native-test`.
- Logging allowlist: `bun apps/tools/check-log-output.mjs`.
- Translations: `bun apps/tools/translations.mjs --check`.
- Server checks: `just server-check`, `cargo fmt --check`, `just server-clippy` (enforces `server/clippy.toml` outbound deadlines), and `just server-test`.
- Mailbox lease formal model: whenever touching `server/src/mailbox_worker.rs`, `server/src/db/mailbox_authorization_repo.rs`, or migrations `0010`–`0012`, follow `.agents/skills/verify-mailbox-lease/SKILL.md`, run `just formal-mailbox-lease`, and record `formal/mailbox-lease/check.sh --record` after confirming the model matches (so `coverage.txt` does not DRIFT in CI).
- GitHub workflows: whenever changing `.github/` or adding/removing a top-level tracked path, update `.github/workflow-triggers.json` and run `just workflow-lint` (`actionlint` + `bun scripts/check_workflows.ts`). Never put `on.pull_request.paths` on a workflow that has an `always()` gate job (use `dorny/paths-filter` instead), and always include the workflow's own file path in its filter.

### Releases & PR workflow

- Default branch is `master` (not `main`).
- `just bump-native <x.y.z>` updates both apps' versions and build numbers; pushing a `vX.Y.Z` tag triggers `Native Release` (Android APKs/iOS archives) and deploys the mainnet server within ~2 minutes. **Never push a release tag while a companion platform PR or an open question about release contents is unresolved.** Follow `docs/native-rewrite/RELEASING.md`.
- Attach PR proof screenshots/videos via `gh pr create|edit|comment --attach <file>` (include short screen recordings for UI motion); never commit proof media or temporary ad-hoc Maestro tests.
- If `gh pr merge` refuses a PR as "part of a stack", merge it via the async REST API: `gh api -X PUT repos/smolcars/noah/pulls/<n>/merge-async -f merge_method=merge -f merge_action=direct_merge -f sha=<head>` (or use `gh stack` with `--remote origin`).

## App architecture details

### Launch and services

- iOS: `NoahApp` / `AppDelegate` start the app; `AppModel` and `Features/Shell/RootView.swift` choose onboarding vs the main app; `Services/AppServices.swift` runs startup side effects (sync, push, backup, server registration) once the wallet is open.
- Android: `NoahApplication` and `MainActivity` start the app; `ui/AppModel.kt` and `ui/NoahApp.kt` choose onboarding vs the main app; `services/AppServices.kt` runs the startup side effects.

### Wallet

- Open and drive the wallet through `WalletSession` (iOS `Services/Wallet/`, Android `services/wallet/`); don't open a separate bark-bolt-ffi wallet elsewhere.
- Bark's daemon never runs (`runDaemon = false`). While the app is in front, the foreground pass in `WalletSession` syncs every 60 s and on resume, runs delegated maintenance and progresses exits. Background refresh and push-triggered jobs run their own bounded passes (`Services/Background`, `services/background`).
- Send, exit, board and recurring flows keep journals so an interrupted operation is reconciled, never resubmitted blindly. Keep that coordination intact when changing them.

### Build variants and identity

- iOS variants come from `Config/<Variant>.xcconfig`; Android from the product flavors in `app/build.gradle.kts`.
- Bundle/application IDs, app groups, widget IDs, keychain items, MMKV files and the Android signing key match the React Native app so the native apps install as in-place updates. Never change them.

### Server API clients

- Clients are generated from `api/openapi.json`: `just generate-api-ios` (into `apps/ios/Noah/API/Generated`) and `just generate-api-android` (into `com.noahwallet.api.generated`).

## Server architecture details

### Router/middleware layout

- Main app in `server/src/main.rs` mounts:
  - `/health` and `/` basic routes,
  - `/v0/*` API routes,
  - `/.well-known/lnurlp/{username}` LNURL pay endpoint.
- Middleware order matters:
  - trace middleware (`trace_layer`) for structured events,
  - Sentry layers,
  - auth middleware on protected routers,
  - user-exists middleware,
  - email-verified middleware (currently warn-only, not hard-blocking).
- Rate limiters (`server/src/rate_limit.rs`):
  - public (stricter),
  - suggestions-specific,
  - authenticated.

## Shared types and contract generation

- Source of truth for shared API types: `server/src/types.rs` (with `utoipa` schemas).
- After an intentional API change, run `just generate-api` to rewrite `api/openapi.json`, then regenerate both app clients and check both apps compile. The `Native API drift` workflow fails when any of these are stale.

## Required coding standards

### Native apps

- Keep the two apps in step: a behavior change lands on both platforms, with shared cases in `apps/fixtures/` when the rule is platform independent. Verify UI changes across light/dark mode and foldables (iPhone Duo closed/bent/open, Android folds), and check `apps/maestro/` selectors whenever changing UI labels.
- iOS: Swift 6 strict concurrency with warnings as errors; SwiftFormat/SwiftLint clean.
- Android: ktlint and detekt clean; keep `verification-metadata.xml` updated when dependencies change; always read Bark wallet SQLite DBs via bundled `androidx.sqlite` (`BundledSQLiteDriver`), never framework `android.database.sqlite.SQLiteDatabase`.
- Log through the app loggers (`Services/Logging/AppLog.swift`, `services/logging/AppLog.kt`). `apps/tools/check-log-output.mjs` fails CI on new print/log sinks.
- Write copy in English in native code, keep identical wording across iOS and Android (or list intentional single-platform strings in `apps/i18n/platform-only.json`), then run `bun apps/tools/translations.mjs` / `--check`; don't hand-edit generated `.xcstrings` / `strings.xml` entries (`AppShortcuts.xcstrings` is hand-translated iOS-only outside GT).
- Don't hand-edit generated API clients or the generated Xcode project.

### Server

- Use `anyhow` for internal error handling.
- Use `ApiError` for HTTP errors.
- Use `tracing` for logs.
- Outbound clients must have deadlines (`just server-clippy` enforces `server/clippy.toml`): use `crate::http_client::outbound(timeout)` instead of `reqwest::Client::new`/`builder`/`reqwest::get`, and `crate::mailbox_worker::connect_ark_server` instead of direct `tonic::Endpoint::connect` / `ServerConnection::connect`.
- Keep SQL in `server/src/db/*` repositories (including test-only queries via `#[cfg(test)]` where needed).
- Add/maintain endpoint tests for behavior changes.

### Unit tests

- Add a unit test only when it adds high value: it guards real behavior or a regression that would otherwise go unnoticed. Don't add low-value or low-quality tests that assert nothing meaningful.
- You may write tests while working to reproduce or prove an issue, but those don't automatically belong in the PR; drop them unless they meet the bar above.

## Security and safety constraints

- Never log mnemonics, private keys, raw signatures, or presigned URLs.
- Preserve k1 one-time-use + TTL behavior.
- Respect route gating and middleware layering.
- Validate user-provided lightning addresses through existing validation paths.
- Keep background job coordination logic intact when touching push/wallet load flows.
- Never change the apps' bundle/application IDs, app groups, keychain/storage identifiers or signing identity.
- Report vulnerabilities as described in `SECURITY.md`.

## High-value files to read first for most tasks

- `apps/ios/project.yml`
- `apps/ios/Noah/App/AppModel.swift`
- `apps/ios/Noah/Features/Shell/RootView.swift`
- `apps/ios/Noah/Services/AppServices.swift`
- `apps/ios/Noah/Services/Wallet/WalletSession.swift`
- `apps/ios/Noah/Services/Server/ServerClient.swift`
- `apps/android/app/build.gradle.kts`
- `apps/android/app/src/main/java/com/noahwallet/ui/AppModel.kt`
- `apps/android/app/src/main/java/com/noahwallet/services/AppServices.kt`
- `apps/android/app/src/main/java/com/noahwallet/services/wallet/WalletSession.kt`
- `apps/android/app/src/main/java/com/noahwallet/services/server/ServerClient.kt`
- `server/src/main.rs`
- `server/src/routes/public_api_v0.rs`
- `server/src/routes/gated_api_v0.rs`
- `server/src/routes/app_middleware.rs`
- `server/src/types.rs`
- `server/src/tests/common.rs`

Behavioral guidelines to reduce common LLM coding mistakes. Merge with project-specific instructions as needed.

**Tradeoff:** These guidelines bias toward caution over speed. For trivial tasks, use judgment.

## 1. Think Before Coding

**Don't assume. Don't hide confusion. Surface tradeoffs.**

Before implementing:

- State your assumptions explicitly. If uncertain, ask.
- If multiple interpretations exist, present them - don't pick silently.
- If a simpler approach exists, say so. Push back when warranted.
- If something is unclear, stop. Name what's confusing. Ask.

## 2. Simplicity First

**Minimum code that solves the problem. Nothing speculative.**

- No features beyond what was asked.
- No abstractions for single-use code.
- No "flexibility" or "configurability" that wasn't requested.
- No error handling for impossible scenarios.
- If you write 200 lines and it could be 50, rewrite it.

Ask yourself: "Would a senior engineer say this is overcomplicated?" If yes, simplify.

## 3. Surgical Changes

**Touch only what you must. Clean up only your own mess.**

When editing existing code:

- Don't "improve" adjacent code, comments, or formatting.
- Don't refactor things that aren't broken.
- Match existing style, even if you'd do it differently.
- If you notice unrelated dead code, mention it - don't delete it.

When your changes create orphans:

- Remove imports/variables/functions that YOUR changes made unused.
- Don't remove pre-existing dead code unless asked.

The test: Every changed line should trace directly to the user's request.

## 4. Goal-Driven Execution

**Define success criteria. Loop until verified.**

Transform tasks into verifiable goals:

- "Add validation" → "Write tests for invalid inputs, then make them pass"
- "Fix the bug" → "Write a test that reproduces it, then make it pass"
- "Refactor X" → "Ensure tests pass before and after"

For multi-step tasks, state a brief plan:

```
1. [Step] → verify: [check]
2. [Step] → verify: [check]
3. [Step] → verify: [check]
```
