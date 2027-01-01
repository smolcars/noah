#!/usr/bin/env bash
set -euo pipefail
shopt -s inherit_errexit 2>/dev/null || true

cd "$(dirname "${BASH_SOURCE[0]}")/.."

usage() {
  cat <<'EOF'
Usage: scripts/capture-screenshots.sh <ios|android> [options]

Capture clean Demo Mode screenshots (Home, Receive, Send, Activity) on a booted
iOS Simulator or connected Android emulator/device.

Options:
  --device <udid|serial>           Target simulator UDID or adb serial (auto-detected if single)
  --out <dir>                      Output directory (default: screenshots/<platform>)
  --theme <both|light|dark>        Appearance(s) to capture (default: both)
  --variant <Mainnet|Signet|Regtest>  App variant (default: Mainnet)
  --build                          Build and install the debug app before capturing
  --app <path>                     Install an explicit .app (iOS) or .apk (Android)
  --pixel-density <n>              iOS screenshot pixel density (default: 3)
  --time <HH:MM>                   Status bar clock (default: 9:41)
  --no-status-bar                  Skip status bar overrides
  --agent-device <path>            Explicit agent-device binary (default: $AGENT_DEVICE or node_modules/.bin/agent-device)
  --bound                          Treat --agent-device as a pre-bound wrapper (no target/session flags)
  -h, --help                       Show this help
EOF
}

[[ $# -ge 1 ]] || { usage >&2; exit 2; }
case "$1" in
  -h|--help) usage; exit 0 ;;
  ios|android) platform="$1"; shift ;;
  *) echo "Unknown platform: $1 (expected ios or android)" >&2; usage >&2; exit 2 ;;
esac

device=""
out_dir=""
theme_mode="both"
variant="Mainnet"
do_build=false
app_path=""
pixel_density="3"
clock_time="9:41"
override_status_bar=true
agent_device="${AGENT_DEVICE:-node_modules/.bin/agent-device}"
bound=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --device) device="${2:?Missing value for --device}"; shift 2 ;;
    --out) out_dir="${2:?Missing value for --out}"; shift 2 ;;
    --theme) theme_mode="${2:?Missing value for --theme}"; shift 2 ;;
    --variant) variant="${2:?Missing value for --variant}"; shift 2 ;;
    --build) do_build=true; shift ;;
    --app) app_path="${2:?Missing value for --app}"; shift 2 ;;
    --pixel-density) pixel_density="${2:?Missing value for --pixel-density}"; shift 2 ;;
    --time) clock_time="${2:?Missing value for --time}"; shift 2 ;;
    --no-status-bar) override_status_bar=false; shift ;;
    --agent-device) agent_device="${2:?Missing value for --agent-device}"; shift 2 ;;
    --bound) bound=true; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

case "$theme_mode" in
  both) themes=(light dark) ;;
  light) themes=(light) ;;
  dark) themes=(dark) ;;
  *) echo "Invalid --theme: $theme_mode (expected both, light, or dark)" >&2; exit 2 ;;
esac

case "$variant" in
  Mainnet) app_id="com.noahwallet.mainnet"; variant_lower="mainnet" ;;
  Signet) app_id="com.noahwallet.signet"; variant_lower="signet" ;;
  Regtest) app_id="com.noahwallet.regtest"; variant_lower="regtest" ;;
  *) echo "Invalid --variant: $variant (expected Mainnet, Signet, or Regtest)" >&2; exit 2 ;;
esac

[[ -n "$out_dir" ]] || out_dir="screenshots/$platform"
[[ -x "$agent_device" ]] || { echo "agent-device not found at $agent_device. Run 'just install' first." >&2; exit 2; }

detect_ios_device() {
  local booted
  booted="$(xcrun simctl list devices booted -j | python3 -c '
import json, sys
data = json.load(sys.stdin)
udids = [d["udid"] for devs in data.get("devices", {}).values() for d in devs if d.get("state") == "Booted"]
print("\n".join(udids))
')"
  local count
  count="$(printf '%s\n' "$booted" | awk 'NF {c++} END {print c+0}')"
  if [[ "$count" != "1" ]]; then
    echo "Expected 1 booted iOS simulator (found $count). Boot one or pass --device <udid>." >&2
    exit 2
  fi
  printf '%s' "$booted"
}

detect_android_device() {
  local serials
  serials="$(adb devices | awk 'NR>1 && $2=="device" {print $1}')"
  local count
  count="$(printf '%s\n' "$serials" | awk 'NF {c++} END {print c+0}')"
  if [[ "$count" != "1" ]]; then
    echo "Expected 1 connected Android device/emulator (found $count). Start one or pass --device <serial>." >&2
    exit 2
  fi
  printf '%s' "$serials"
}

if [[ "$platform" == ios ]]; then
  command -v xcrun >/dev/null
  if [[ -z "$device" && ( "$bound" == false || "$override_status_bar" == true ) ]]; then
    device="$(detect_ios_device)"
  fi
else
  command -v adb >/dev/null
  if [[ -z "$device" && ( "$bound" == false || "$override_status_bar" == true ) ]]; then
    device="$(detect_android_device)"
  fi
fi

if [[ "$do_build" == true ]]; then
  if [[ "$platform" == ios ]]; then
    just ios-native-build "$variant"
    app_path="apps/ios/build/DerivedData/Build/Products/Debug-${variant}-iphonesimulator/Noah.app"
  else
    just android-native-build "$variant"
    app_path="apps/android/app/build/outputs/apk/${variant_lower}/debug/app-${variant_lower}-debug.apk"
  fi
fi

target=()
private_state_dir=""
if [[ "$bound" == false ]]; then
  if [[ "$platform" == ios ]]; then
    target=(--platform ios --udid "$device" --session "noah-screenshots-$device")
  else
    target=(--platform android --serial "$device" --session "noah-screenshots-$device")
  fi
  # Private daemon so we never collide with another agent-device version or live session.
  private_state_dir="$(mktemp -d)"
  export AGENT_DEVICE_STATE_DIR="$private_state_dir"
fi

ad() {
  "$agent_device" "$@" ${target[@]+"${target[@]}"}
}

status_bar_applied=false
android_demo_applied=false
cleanup() {
  if [[ "$status_bar_applied" == true ]]; then
    xcrun simctl status_bar "$device" clear >/dev/null 2>&1 || true
  fi
  if [[ "$android_demo_applied" == true ]]; then
    adb -s "$device" shell am broadcast -a com.android.systemui.demo -e command exit >/dev/null 2>&1 || true
  fi
  if [[ -n "$private_state_dir" ]]; then
    "$agent_device" daemon stop >/dev/null 2>&1 || true
    rm -rf "$private_state_dir"
  fi
}
trap cleanup EXIT

apply_status_bar() {
  [[ "$override_status_bar" == true ]] || return 0
  if [[ "$platform" == ios ]]; then
    xcrun simctl status_bar "$device" override \
      --time "$clock_time" \
      --dataNetwork wifi \
      --wifiMode active \
      --wifiBars 3 \
      --cellularMode active \
      --cellularBars 4 \
      --batteryState discharging \
      --batteryLevel 100 \
      --operatorName ""
    status_bar_applied=true
  else
    local hhmm
    hhmm="$(printf '%s' "$clock_time" | awk -F: '{printf "%02d%02d", $1+0, $2+0}')"
    adb -s "$device" shell settings put global sysui_demo_allowed 1
    adb -s "$device" shell am broadcast -a com.android.systemui.demo -e command enter >/dev/null
    adb -s "$device" shell am broadcast -a com.android.systemui.demo -e command clock -e hhmm "$hhmm" >/dev/null
    adb -s "$device" shell am broadcast -a com.android.systemui.demo -e command battery -e level 100 -e plugged false >/dev/null
    adb -s "$device" shell am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4 -e fully true >/dev/null
    adb -s "$device" shell am broadcast -a com.android.systemui.demo -e command network -e mobile show -e datatype "" -e level 4 -e fully true >/dev/null
    adb -s "$device" shell am broadcast -a com.android.systemui.demo -e command notifications -e visible false >/dev/null
    android_demo_applied=true
  fi
}

snap() {
  local dest="$1"
  mkdir -p "$(dirname "$dest")"
  if [[ "$platform" == ios ]]; then
    ad screenshot "$dest" --pixel-density "$pixel_density"
  else
    ad screenshot "$dest"
  fi
}

open_demo() {
  if [[ "$platform" == ios ]]; then
    ad open "$app_id" --relaunch --launch-args=-demo-mode
  else
    ad open "$app_id" --relaunch --activity "$app_id/com.noahwallet.MainActivity" \
      --launch-args=--ez --launch-args=demo_mode --launch-args=true
  fi
  ad wait 'label="Home"' 60000
}

fill_send_step2() {
  ad press 'label="Send"' --settle --timeout 2000
  ad press 'id="send-key-1"'
  ad press 'id="send-key-0"'
  ad press 'id="send-key-0"'
  ad press 'id="send-key-0"'
  ad press 'id="send-continue"' --settle --timeout 2000
  ad press 'id="send-recipient"' --settle --timeout 2000
  ad fill 'id="send-recipient"' "satoshi@noahwallet.io" --settle --timeout 3000
  ad wait 'id="send-note"' 5000
  ad fill 'id="send-note"' "Have some sats!" --settle --timeout 2000
  # Back -> Next preserves recipient and note while dismissing the software keyboard cleanly.
  ad press 'label="Back"' --settle --timeout 2000
  ad press 'id="send-continue"' --settle --timeout 2000
  ad wait 'id="send-note"' 5000
}

if [[ -n "$app_path" ]]; then
  [[ -e "$app_path" ]] || { echo "App artifact not found: $app_path" >&2; exit 2; }
  ad install "$app_id" "$app_path"
fi

open_demo
apply_status_bar
ad settings appearance "${themes[0]}"
ad wait 'label="Home"' 15000

first="${themes[0]}"
echo "Capturing $platform ($first)..."
snap "$out_dir/$first/01-home.png"

ad press 'label="Receive"' --settle --timeout 2000
snap "$out_dir/$first/02-receive.png"

ad press 'label="Activity"' --settle --timeout 2000
snap "$out_dir/$first/04-activity.png"

fill_send_step2
snap "$out_dir/$first/03-send.png"

if [[ "${#themes[@]}" -gt 1 ]]; then
  second="${themes[1]}"
  echo "Capturing $platform ($second)..."
  ad settings appearance "$second"
  # Already on Send step 2 with no keyboard — capture it first, then walk the other tabs.
  snap "$out_dir/$second/03-send.png"

  ad press 'label="Back"' --settle --timeout 2000
  ad press 'label="Home"' --settle --timeout 2000
  snap "$out_dir/$second/01-home.png"

  ad press 'label="Receive"' --settle --timeout 2000
  snap "$out_dir/$second/02-receive.png"

  ad press 'label="Activity"' --settle --timeout 2000
  snap "$out_dir/$second/04-activity.png"
fi

echo "Done. Screenshots written to $out_dir"
