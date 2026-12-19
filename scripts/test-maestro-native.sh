#!/usr/bin/env bash
set -euo pipefail
shopt -s inherit_errexit 2>/dev/null || true

cd "$(dirname "${BASH_SOURCE[0]}")/.."
platform="${1:?Usage: test-maestro-native.sh android <apk> <emulator-serial> [smoke|funded|all]}"
artifact="${2:?Pass the regtest APK}"
device="${3:?Pass an explicit emulator serial}"
suite="${4:-all}"
maestro_command="${MAESTRO_COMMAND:-maestro}"
output="${MAESTRO_DEBUG_OUTPUT:-${TMPDIR:-/tmp}/noah-native-maestro-$device}"
export MAESTRO_DRIVER_STARTUP_TIMEOUT="${MAESTRO_DRIVER_STARTUP_TIMEOUT:-120000}"
[[ "$platform" == android ]] || { echo 'The native Maestro flows run on Android only.' >&2; exit 2; }
case "$suite" in all|smoke|funded) ;; *) echo "Unknown suite: $suite" >&2; exit 2 ;; esac
mkdir -p "$output"

command -v adb >/dev/null
[[ "$device" == emulator-* ]] || { echo 'Use an emulator serial.' >&2; exit 2; }
deadline=$((SECONDS + 300))
until [[ "$(adb -s "$device" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; do
  if ((SECONDS >= deadline)); then echo "Timed out booting $device" >&2; exit 1; fi
  sleep 2
done
[[ "$(adb -s "$device" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
adb -s "$device" install -r "$artifact"
# No animations (the app's reduced-motion path) for speed, and mobile data only: the
# emulator's Wi-Fi can reconnect mid-payment and leave a send's outcome uncertain.
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb -s "$device" shell settings put global "$scale" 0
done
adb -s "$device" shell svc wifi disable
trap 'adb -s "$device" logcat -d > "$output/logcat.txt" 2>&1 || true' EXIT

run_flows() {
  local name="$1"
  shift
  "$maestro_command" --platform android test --udid "$device" --no-reinstall-driver \
    --format JUNIT --output "$output/$name.xml" --debug-output "$output/$name" \
    --test-output-dir "$output/$name" "$@"
}

read_funding_clipboard() {
  local grpc_port="${MAESTRO_EMULATOR_GRPC_PORT:?Launch this emulator with -grpc <port> -grpc-use-token and pass MAESTRO_EMULATOR_GRPC_PORT}"
  local discovery="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}/avd/running"
  if [[ "$(uname)" == Darwin ]]; then discovery="$HOME/Library/Caches/TemporaryItems/avd/running"; fi
  local token=""
  for info in "$discovery"/pid_*.ini; do
    if [[ -f "$info" ]] && grep -q "^grpc.port=$grpc_port$" "$info"; then
      token="$(sed -n 's/^grpc.token=//p' "$info")"; break
    fi
  done
  : "${token:?No emulator gRPC token found}"
  grpcurl -max-time 30 -plaintext -H "authorization: Bearer $token" \
    -import-path "${ANDROID_HOME:?Set ANDROID_HOME}/emulator/lib" -proto emulator_controller.proto \
    "localhost:$grpc_port" android.emulation.control.EmulatorController/getClipboard | jq -r '.text'
}

pay_funding_invoice() {
  local request invoice ark
  request="$(read_funding_clipboard)" || return
  invoice="$(sed -n 's/.*[?&]lightning=\([^&]*\).*/\1/p' <<<"$request")"
  ark="$(sed -n 's/.*[?&]ark=\([^&]*\).*/\1/p' <<<"$request")"
  [[ "$invoice" == lnbcrt* && "$ark" == tark1* ]] || { echo 'Expected a regtest payment request in the clipboard.' >&2; return 1; }
  # The caller owns the stack lifecycle. This only pays the job's own invoice from LND; no blocks are mined.
  local -a lncli
  read -ra lncli <<<"${MAESTRO_LNCLI:-just lncli}"
  "${lncli[@]}" payinvoice --force --timeout 60s "$invoice" >/dev/null || return
  printf '%s' "$ark"
}

run_funded() {
  local skip_create="${1:-false}"
  run_flows funded-setup -e "SKIP_CREATE_WALLET=$skip_create" apps/maestro/subflows/fund-wallet.yml
  local ark
  ark="$(pay_funding_invoice)"
  # The funded folder on its own: config.yaml's ordered smoke chain can't match the funded tag.
  run_flows funded --include-tags funded -e "ARK=$ark" apps/maestro/funded
}

if [[ "$suite" == smoke ]]; then
  run_flows smoke --include-tags smoke apps/maestro
elif [[ "$suite" == funded ]]; then
  run_funded false
else
  # Single-wallet full run in two Maestro invocations instead of four (~20 s saved in JVM/driver startup):
  # 1) onboard, smoke-pre, and copy the 10k-sat funding request on one wallet;
  # 2) host pays the invoice from LND;
  # 3) funded send, then delete-wallet and restore-validation on the same wallet.
  smoke_pre=(apps/maestro/smoke/onboard-and-receive.yml apps/maestro/smoke/amountless-request.yml)
  smoke_post=(apps/maestro/smoke/delete-wallet.yml apps/maestro/smoke/restore-validation.yml)
  funded_flows=(apps/maestro/funded/*.yml)
  for flow in apps/maestro/smoke/*.yml; do
    case " ${smoke_pre[*]} ${smoke_post[*]} " in
      *" $flow "*) ;;
      *) echo "Smoke flow missing from all-mode list: $flow" >&2; exit 2 ;;
    esac
  done
  run_flows smoke-pre-and-fund -e "SKIP_CREATE_WALLET=true" "${smoke_pre[@]}" apps/maestro/subflows/fund-wallet.yml
  ark="$(pay_funding_invoice)"
  run_flows funded-and-smoke-post -e "ARK=$ark" "${funded_flows[@]}" "${smoke_post[@]}"
fi
