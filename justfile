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
    cd apps/ios && xcodegen generate

ios-native-build variant="Regtest": ios-native-generate
    cd apps/ios && xcodebuild -project Noah.xcodeproj -scheme {{ if variant == "Mainnet" { "Noah" } else { "Noah-" + variant } }} -destination "generic/platform=iOS Simulator" -derivedDataPath build/DerivedData build

ios-native-test variant="Regtest" device="iPhone 17": ios-native-generate
    cd apps/ios && xcodebuild -project Noah.xcodeproj -scheme {{ if variant == "Mainnet" { "Noah" } else { "Noah-" + variant } }} -destination "platform=iOS Simulator,name={{ device }}" -derivedDataPath build/DerivedData test

# Native Android app (apps/android). variant: Regtest | Signet | Mainnet
android-native-build variant="Regtest" *args:
    #!/usr/bin/env bash
    set -euo pipefail
    variant="$1"; shift
    abi_args=()
    has_abi=false
    for arg in "$@"; do
        case "$arg" in
            -PnoahAbis=*|-PnoahAbis) has_abi=true ;;
        esac
    done
    if [[ "$has_abi" == false ]]; then
        if [[ -n "${NOAH_ABIS:-}" ]]; then
            abi_args=("-PnoahAbis=$NOAH_ABIS")
        else
            case "$(uname -m)" in
                arm64|aarch64) abi_args=("-PnoahAbis=arm64-v8a") ;;
                x86_64|amd64) abi_args=("-PnoahAbis=x86_64") ;;
            esac
        fi
    fi
    cd apps/android
    ./gradlew "${abi_args[@]}" ":app:assemble${variant}Debug" "$@"

android-native-install variant="Regtest" *args:
    #!/usr/bin/env bash
    set -euo pipefail
    variant="$1"; shift
    abi_args=()
    has_abi=false
    for arg in "$@"; do
        case "$arg" in
            -PnoahAbis=*|-PnoahAbis) has_abi=true ;;
        esac
    done
    if [[ "$has_abi" == false ]]; then
        if [[ -n "${NOAH_ABIS:-}" ]]; then
            abi_args=("-PnoahAbis=$NOAH_ABIS")
        else
            target_abi=""
            if command -v adb >/dev/null 2>&1; then
                if [[ -n "${ANDROID_SERIAL:-}" ]]; then
                    target_abi="$(adb -s "$ANDROID_SERIAL" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || true)"
                else
                    device_count="$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {c++} END {print c+0}')"
                    if [[ "$device_count" == "1" ]]; then
                        target_abi="$(adb shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || true)"
                    fi
                fi
            fi
            case "$target_abi" in
                arm64-v8a|x86_64) abi_args=("-PnoahAbis=$target_abi") ;;
                *)
                    case "$(uname -m)" in
                        arm64|aarch64) abi_args=("-PnoahAbis=arm64-v8a") ;;
                    esac
                    ;;
            esac
        fi
    fi
    cd apps/android
    ./gradlew "${abi_args[@]}" ":app:install${variant}Debug" "$@"

android-native-test *args:
    #!/usr/bin/env bash
    set -euo pipefail
    fork_args=()
    has_forks=false
    for arg in "$@"; do
        case "$arg" in
            -PnoahTestForks=*|-PnoahTestForks) has_forks=true ;;
        esac
    done
    if [[ "$has_forks" == false ]]; then
        cpus="$(getconf _NPROCESSORS_ONLN 2>/dev/null || nproc 2>/dev/null || echo 6)"
        forks=$(( cpus / 2 ))
        (( forks < 3 )) && forks=3
        (( forks > 6 )) && forks=6
        fork_args=("-PnoahTestForks=$forks")
    fi
    cd apps/android
    ./gradlew "${fork_args[@]}" :app:testRegtestDebugUnitTest "$@"

# GitHub workflows: actionlint, then the checks for path filters, conditions and concurrency groups.
workflow-lint:
    actionlint
    bun scripts/check_workflows.ts

# Native lint and format (apps/ios, apps/android). Tools come from the Nix shell; the pre-commit hook runs the same checks.
native-lint: ios-native-lint android-native-lint

native-format:
    cd apps/ios && swiftformat .
    cd apps/android && ktlint --format --relative "**/*.kt" "**/*.kts" "!**/build/**" "!**/generated/**"

ios-native-lint:
    cd apps/ios && swiftformat --lint . && swiftlint lint --strict

android-native-lint:
    cd apps/android && ktlint --relative "**/*.kt" "**/*.kts" "!**/build/**" "!**/generated/**"
    cd apps/android && detekt --input . --excludes "**/build/**,**/generated/**" --build-upon-default-config --all-rules --config Config/detekt/detekt.yml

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

down:
    ./scripts/ark-dev.sh down

stop:
    ./scripts/ark-dev.sh stop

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
