# Noah Wallet Justfile

set positional-arguments := true

# Default recipe to display available commands
default:
    @just --list

# Format server Rust code
fmt:
    cargo fmt --all

# Install dependencies
install:
    bun install

# Bump native Android and iOS versions and build numbers
bump-native *args:
    bun scripts/bump_native_version.ts {{ args }}

# Refresh the BTC Map snapshot bundled with the apps
btcmap-snapshot:
    bun run btcmap:snapshot

# Refresh the GeoNames city index bundled with the apps
geonames-snapshot:
    bun run geonames:snapshot

# Native iOS app (apps/ios). variant: Regtest | Signet | Mainnet
ios-native-generate:
    #!/usr/bin/env bash
    set -euo pipefail
    xcodegen_bin="$(command -v xcodegen || true)"
    if [[ -z "$xcodegen_bin" ]]; then
        for candidate in /opt/homebrew/bin/xcodegen /usr/local/bin/xcodegen; do
            if [[ -x "$candidate" ]]; then
                xcodegen_bin="$candidate"
                break
            fi
        done
    fi
    if [[ -z "$xcodegen_bin" ]]; then
        echo "Error: xcodegen not found on PATH or under /opt/homebrew/bin or /usr/local/bin (install with: brew install xcodegen)" >&2
        exit 127
    fi
    cd apps/ios && "$xcodegen_bin" generate --use-cache

ios-native-build variant="Regtest" *args: ios-native-generate
    #!/usr/bin/env bash
    set -euo pipefail
    variant="$1"; shift
    scheme=$([[ "$variant" == "Mainnet" ]] && echo "Noah" || echo "Noah-$variant")
    cache_dir="${NOAH_IOS_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/noah/ios}"
    mkdir -p "$cache_dir"
    cache_dir="$(cd "$cache_dir" && pwd)"
    is_release=false
    has_jobs=false
    prev=""
    for arg in "$@"; do
        if [[ "$prev" == "-configuration" && "$arg" == Release* ]]; then
            is_release=true
        fi
        if [[ "$arg" == "-jobs" ]]; then
            has_jobs=true
        fi
        prev="$arg"
    done
    jobs_args=()
    if [[ "$has_jobs" == false && -n "${NOAH_XCODE_JOBS:-}" ]]; then
        jobs_args=(-jobs "$NOAH_XCODE_JOBS")
    fi
    debug_args=()
    if [[ "$is_release" == false ]]; then
        debug_args=(
            "ARCHS=$(uname -m)"
            ONLY_ACTIVE_ARCH=YES
            ENABLE_DEBUG_DYLIB=NO
            COMPILATION_CACHE_ENABLE_CACHING=YES
            "COMPILATION_CACHE_CAS_PATH=$cache_dir/CompilationCache.noindex"
        )
    fi
    cd apps/ios
    lockfile="Noah.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
    if [[ ! -f "$lockfile" ]]; then
        echo "Missing $lockfile; restore it with: git checkout -- apps/ios/$lockfile" >&2
        exit 1
    fi
    spm_key="$(shasum -a 256 "$lockfile" Packages/SentryBinary/Package.swift | shasum -a 256 | awk '{print substr($1, 1, 16)}')"
    xcodebuild -project Noah.xcodeproj -scheme "$scheme" \
        -destination "generic/platform=iOS Simulator" \
        -clonedSourcePackagesDirPath "$cache_dir/SourcePackages-$spm_key" \
        -derivedDataPath build/DerivedData \
        ${jobs_args[@]+"${jobs_args[@]}"} \
        ${debug_args[@]+"${debug_args[@]}"} \
        "$@" build

# Runs NoahTests on a simulator. Set NOAH_REGTEST_LIVE=0 to skip live regtest checks (or =1 to require them).
ios-native-test variant="Regtest" device="iPhone 17" *args: ios-native-generate
    #!/usr/bin/env bash
    set -euo pipefail
    variant="$1"; device="$2"; shift 2
    scheme=$([[ "$variant" == "Mainnet" ]] && echo "Noah" || echo "Noah-$variant")
    cache_dir="${NOAH_IOS_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/noah/ios}"
    mkdir -p "$cache_dir"
    cache_dir="$(cd "$cache_dir" && pwd)"
    is_release=false
    has_jobs=false
    prev=""
    for arg in "$@"; do
        if [[ "$prev" == "-configuration" && "$arg" == Release* ]]; then
            is_release=true
        fi
        if [[ "$arg" == "-jobs" ]]; then
            has_jobs=true
        fi
        prev="$arg"
    done
    jobs_args=()
    if [[ "$has_jobs" == false && -n "${NOAH_XCODE_JOBS:-}" ]]; then
        jobs_args=(-jobs "$NOAH_XCODE_JOBS")
    fi
    debug_args=()
    if [[ "$is_release" == false ]]; then
        debug_args=(
            ENABLE_DEBUG_DYLIB=NO
            COMPILATION_CACHE_ENABLE_CACHING=YES
            "COMPILATION_CACHE_CAS_PATH=$cache_dir/CompilationCache.noindex"
        )
    fi
    cd apps/ios
    lockfile="Noah.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
    if [[ ! -f "$lockfile" ]]; then
        echo "Missing $lockfile; restore it with: git checkout -- apps/ios/$lockfile" >&2
        exit 1
    fi
    spm_key="$(shasum -a 256 "$lockfile" Packages/SentryBinary/Package.swift | shasum -a 256 | awk '{print substr($1, 1, 16)}')"
    export TEST_RUNNER_NOAH_TEST_FSYNC="${TEST_RUNNER_NOAH_TEST_FSYNC:-${NOAH_TEST_FSYNC:-1}}"
    if [[ -n "${TEST_RUNNER_NOAH_REGTEST_LIVE:-}" ]]; then
        export TEST_RUNNER_NOAH_REGTEST_LIVE
    elif [[ -n "${NOAH_REGTEST_LIVE:-}" ]]; then
        export TEST_RUNNER_NOAH_REGTEST_LIVE="$NOAH_REGTEST_LIVE"
    fi
    xcodebuild -project Noah.xcodeproj -scheme "$scheme" \
        -destination "platform=iOS Simulator,name=$device" \
        -clonedSourcePackagesDirPath "$cache_dir/SourcePackages-$spm_key" \
        -derivedDataPath build/DerivedData \
        -parallel-testing-enabled NO \
        -collect-test-diagnostics never \
        ${jobs_args[@]+"${jobs_args[@]}"} \
        ${debug_args[@]+"${debug_args[@]}"} \
        "$@" test

# Native Android app (apps/android). variant: Regtest | Signet | Mainnet
android-native-build variant="Regtest" *args:
    #!/usr/bin/env bash
    set -euo pipefail
    variant="$1"; shift
    has_abi=false
    for arg in "$@"; do
        [[ "$arg" == -PnoahAbis=* ]] && has_abi=true
    done
    abi_args=()
    if [[ "$has_abi" == false && -n "${NOAH_ABIS:-}" ]]; then
        abi_args=("-PnoahAbis=$NOAH_ABIS")
    fi
    cd apps/android
    ./gradlew ${abi_args[@]+"${abi_args[@]}"} ":app:assemble${variant}Debug" "$@"

android-native-install variant="Regtest" *args:
    #!/usr/bin/env bash
    set -euo pipefail
    variant="$1"; shift
    has_abi=false
    for arg in "$@"; do
        [[ "$arg" == -PnoahAbis=* ]] && has_abi=true
    done
    abi_args=()
    if [[ "$has_abi" == false ]]; then
        if [[ -n "${NOAH_ABIS:-}" ]]; then
            abi_args=("-PnoahAbis=$NOAH_ABIS")
        else
            target_abi=""
            if command -v adb >/dev/null 2>&1; then
                if [[ -n "${ANDROID_SERIAL:-}" ]]; then
                    target_abi="$(adb -s "$ANDROID_SERIAL" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || true)"
                else
                    adb_devices="$(adb devices 2>/dev/null || true)"
                    device_count="$(printf '%s\n' "$adb_devices" | awk 'NR>1 && $2=="device" {c++} END {print c+0}')"
                    if [[ "$device_count" == "1" ]]; then
                        target_abi="$(adb shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || true)"
                    fi
                fi
            fi
            case "$target_abi" in
                arm64-v8a|x86_64) abi_args=("-PnoahAbis=$target_abi") ;;
                *) abi_args=("-PnoahAbis=arm64-v8a,x86_64") ;;
            esac
        fi
    fi
    cd apps/android
    ./gradlew ${abi_args[@]+"${abi_args[@]}"} ":app:install${variant}Debug" "$@"

android-native-test *args:
    #!/usr/bin/env bash
    set -euo pipefail
    cd apps/android
    ./gradlew :app:testRegtestDebugUnitTest "$@"

# GitHub workflows: actionlint, then the checks for path filters, conditions and concurrency groups.
workflow-lint:
    actionlint
    bun scripts/check_workflows.ts

# Native lint and format (apps/ios, apps/android). Tools come from the Nix shell; the pre-commit hook runs the same checks.
native-lint:
    #!/usr/bin/env bash
    set -euo pipefail
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    just ios-native-lint >"$tmp/ios.log" 2>&1 & p_ios=$!
    just android-native-lint >"$tmp/android.log" 2>&1 & p_android=$!
    status=0
    wait "$p_ios" || status=1
    wait "$p_android" || status=1
    cat "$tmp/ios.log"
    cat "$tmp/android.log"
    exit "$status"

native-format:
    #!/usr/bin/env bash
    set -euo pipefail
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    (cd apps/ios && swiftformat .) >"$tmp/ios.log" 2>&1 & p_ios=$!
    (cd apps/android && ktlint --format --relative "**/*.kt" "**/*.kts" "!**/build/**" "!**/generated/**") >"$tmp/android.log" 2>&1 & p_android=$!
    status=0
    wait "$p_ios" || status=1
    wait "$p_android" || status=1
    cat "$tmp/ios.log"
    cat "$tmp/android.log"
    exit "$status"

ios-native-lint:
    #!/usr/bin/env bash
    set -euo pipefail
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    cd apps/ios
    swiftformat --lint . >"$tmp/swiftformat.log" 2>&1 & p_fmt=$!
    swiftlint lint --strict >"$tmp/swiftlint.log" 2>&1 & p_lint=$!
    status=0
    wait "$p_fmt" || status=1
    wait "$p_lint" || status=1
    cat "$tmp/swiftformat.log"
    cat "$tmp/swiftlint.log"
    exit "$status"

android-native-lint:
    #!/usr/bin/env bash
    set -euo pipefail
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    cd apps/android
    ktlint --relative "**/*.kt" "**/*.kts" "!**/build/**" "!**/generated/**" >"$tmp/ktlint.log" 2>&1 & p_kt=$!
    detekt --parallel --input . --excludes "**/build/**,**/generated/**" --build-upon-default-config --all-rules --config Config/detekt/detekt.yml >"$tmp/detekt.log" 2>&1 & p_detekt=$!
    status=0
    wait "$p_kt" || status=1
    wait "$p_detekt" || status=1
    cat "$tmp/ktlint.log"
    cat "$tmp/detekt.log"
    exit "$status"

# Server commands
server:
    bacon

server-build:
    cargo build

server-test:
    cargo test

server-check:
    cargo check

# The clippy check CI runs: outbound clients must be built with a deadline (server/clippy.toml)
server-clippy:
    cargo clippy --all-targets --all-features -- -A clippy::all -D clippy::disallowed_methods

# Model-check the mailbox worker lease (formal/mailbox-lease); needs Java 17+
formal-mailbox-lease:
    formal/mailbox-lease/check.sh

# Regenerate api/openapi.json after an intentional API change
generate-api:
    UPDATE_OPENAPI=1 cargo test -p server --bin server openapi::export

# Regenerate the iOS client in apps/ios/Noah/API/Generated from api/openapi.json
generate-api-ios:
    rm -rf apps/ios/Noah/API/Generated && mkdir -p apps/ios/Noah/API/Generated
    swift run --package-path apps/ios/Tools/OpenAPIGenerator swift-openapi-generator generate --config apps/ios/Noah/API/openapi-generator-config.yaml --output-directory apps/ios/Noah/API/Generated api/openapi.json

# Regenerate the Kotlin client with checksum-pinned Fabrikt
generate-api-android:
    python3 apps/android/tools/generate-api.py

# Start ngrok tunnel to localhost:3000
ngrok:
    ngrok http 3000 --domain $(cat .ngrok-domain)

# Load testing (requires server running on localhost:3000)
load-test-regtest users="30" time="2m" host="http://localhost:3000":
    LOADTEST_SCENARIO=all LOADTEST_HOST={{ host }} cargo run --bin loadtest --features loadtest --release -- --users {{ users }} --run-time {{ time }} --host {{ host }} --report-file report.html

# Load testing (requires server running on localhost:3000)
load-test-signet users="30" time="2m" host="https://signet.noahwallet.io":
    LOADTEST_SCENARIO=all LOADTEST_HOST={{ host }} cargo run --bin loadtest --features loadtest --release -- --users {{ users }} --run-time {{ time }} --host {{ host }} --report-file report.html

# Run tests
test:
    cargo test

# Local regtest environment commands
setup-everything:
    ./scripts/ark-dev.sh setup-everything

up:
    ./scripts/ark-dev.sh up

# Lightweight Postgres + Dragonfly only (for `just server-test` without the 11-container Ark stack)
up-server-deps:
    ./scripts/ark-dev.sh up-server-deps

down:
    ./scripts/ark-dev.sh down

stop:
    ./scripts/ark-dev.sh stop

# Stop idle Gradle/Kotlin daemons to reclaim RAM between tasks
stop-daemons:
    cd apps/android && ./gradlew --stop

# Remove this checkout's local build outputs (keeps shared ~/.cache/noah and ~/.gradle/caches intact)
clean-builds:
    rm -rf apps/ios/build apps/android/app/build apps/android/appfunctions/build target

# Ark dev shortcuts - pass arguments directly
bark *args:
    ./scripts/ark-dev.sh bark "$@"

aspd *args:
    ./scripts/ark-dev.sh aspd "$@"

bcli *args:
    ./scripts/ark-dev.sh bcli "$@"

lncli *args:
    ./scripts/ark-dev.sh lncli "$@"

cln *args:
    ./scripts/ark-dev.sh cln "$@"

# Bitcoin commands
create-wallet:
    ./scripts/ark-dev.sh create-wallet

create-bark-wallet:
    ./scripts/ark-dev.sh create-bark-wallet

create-barkd-wallet:
    ./scripts/ark-dev.sh create-barkd-wallet

generate blocks="101":
    ./scripts/ark-dev.sh generate {{ blocks }}

fund-aspd amount:
    ./scripts/ark-dev.sh fund-aspd {{ amount }}

send-to address amount:
    ./scripts/ark-dev.sh send-to {{ address }} {{ amount }}

# Lightning commands
setup-lightning:
    ./scripts/ark-dev.sh setup-lightning-channels
