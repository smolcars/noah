#!/usr/bin/env bash
set -euo pipefail
shopt -s inherit_errexit 2>/dev/null || true

cd "$(dirname "${BASH_SOURCE[0]}")/.."
platform="${1:?Usage: test-maestro-native.sh android <apk> <emulator-serial> [smoke|funded|all]}"
artifact="${2:?Pass the regtest APK}"
device="${3:?Pass an explicit emulator serial}"
suite="${4:-all}"
agent_device=node_modules/.bin/agent-device
target=(--platform android --serial "$device" --session noah-flows)
output="${MAESTRO_DEBUG_OUTPUT:-${TMPDIR:-/tmp}/noah-native-maestro-$device}"
[[ "$platform" == android ]] || { echo 'The native Maestro flows run on Android only.' >&2; exit 2; }
case "$suite" in all|smoke|funded) ;; *) echo "Unknown suite: $suite" >&2; exit 2 ;; esac
mkdir -p "$output"
rm -rf "$output/agent-device" "$output/failure.png"

command -v adb >/dev/null
[[ -x "$agent_device" ]] || { echo 'Run "just install" first: agent-device comes from package.json.' >&2; exit 2; }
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
# A private daemon: the default one in ~/.agent-device may be another version with live sessions. It refuses a
# state folder under a group-writable parent, so this can't live in $output.
AGENT_DEVICE_STATE_DIR="$(mktemp -d)"
export AGENT_DEVICE_STATE_DIR
collect_logs() {
  "$agent_device" daemon stop >/dev/null 2>&1 || true
  mkdir -p "$output/agent-device"
  cp -R "$AGENT_DEVICE_STATE_DIR/daemon.log" "$AGENT_DEVICE_STATE_DIR/sessions" "$output/agent-device" 2>/dev/null || true
  rm -rf "$AGENT_DEVICE_STATE_DIR"
  adb -s "$device" logcat -d > "$output/logcat.txt" 2>&1 || true
}
trap collect_logs EXIT

# Replays flows in one session, so each starts where the last left the app (`agent-device test` closes it).
run_flows() {
  local variable="$1" flow
  shift
  for flow in "$@"; do
    echo "$flow"
    "$agent_device" replay "$flow" --maestro "${target[@]}" -e "$variable" --timeout 180000 && continue
    "$agent_device" screenshot "$output/failure.png" "${target[@]}" >/dev/null || true
    return 1
  done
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
  run_flows SKIP_CREATE_WALLET=false apps/maestro/subflows/fund-wallet.yml
  local ark
  ark="$(pay_funding_invoice)"
  run_flows "ARK=$ark" "${funded_flows[@]}"
}

# Each run uses one wallet, so order matters: delete-wallet leaves the app on Welcome for restore-validation.
smoke_pre=(apps/maestro/smoke/onboard-and-receive.yml apps/maestro/smoke/amountless-request.yml)
smoke_post=(apps/maestro/smoke/delete-wallet.yml apps/maestro/smoke/restore-validation.yml)
funded_flows=(apps/maestro/funded/*.yml)
for flow in apps/maestro/smoke/*.yml; do
  case " ${smoke_pre[*]} ${smoke_post[*]} " in
    *" $flow "*) ;;
    *) echo "Smoke flow missing from the ordered list: $flow" >&2; exit 2 ;;
  esac
done

if [[ "$suite" == smoke ]]; then
  run_flows SKIP_CREATE_WALLET=false "${smoke_pre[@]}" "${smoke_post[@]}"
elif [[ "$suite" == funded ]]; then
  run_funded
else
  # One wallet for everything: smoke-pre and the funding request, the host pays it from LND, then the
  # funded send, delete-wallet and restore-validation.
  run_flows SKIP_CREATE_WALLET=true "${smoke_pre[@]}" apps/maestro/subflows/fund-wallet.yml
  ark="$(pay_funding_invoice)"
  run_flows "ARK=$ark" "${funded_flows[@]}" "${smoke_post[@]}"
fi
