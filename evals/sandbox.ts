import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { EvalCase, MockState, ToolCallRecord } from "./types.ts";

export interface SandboxHandle {
  rootDir: string;
  repoDir: string;
  workDir: string;
  metaDir: string;
  binDir: string;
  nixBinDir: string;
  toolLogPath: string;
  env: Record<string, string>;
  cleanup: () => void;
}

const TOOLING_COPY_PATHS = [
  "AGENTS.md",
  "CLAUDE.md",
  ".agents",
  ".claude",
  "justfile",
  "flake.nix",
  "lefthook.yml",
  "package.json",
  "scripts/ark-dev.sh",
  "scripts/check_workflows.ts",
  "scripts/docker-compose.yml",
  "apps/tools/check-log-output.mjs",
  "apps/tools/TRANSLATIONS.md",
  "server/clippy.toml",
  "formal/mailbox-lease",
  ".github/workflow-triggers.json",
  ".github/workflows",
];

function copyPathIfExists(srcBase: string, dstBase: string, relPath: string) {
  const src = path.join(srcBase, relPath);
  if (!fs.existsSync(src)) return;
  const dst = path.join(dstBase, relPath);
  fs.mkdirSync(path.dirname(dst), { recursive: true });
  fs.cpSync(src, dst, { recursive: true, verbatimSymlinks: true });
}

function writeExecutable(filePath: string, content: string) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  fs.writeFileSync(filePath, content, { mode: 0o755 });
}

function findRealBinary(candidates: string[]): string | null {
  for (const c of candidates) {
    if (fs.existsSync(c)) return c;
  }
  return null;
}

function findRealJust(): string {
  // Prefer nix store just (matches nix develop), fallback to homebrew
  try {
    const out = execFileSync("bash", [
      "-c",
      'ls /nix/store/*-just-*/bin/just /opt/homebrew/bin/just 2>/dev/null | head -n 1',
    ], { encoding: "utf8" }).trim();
    if (out) return out;
  } catch {
    // ignore
  }
  return "/opt/homebrew/bin/just";
}

function findRealBunDir(): string {
  const bunBin = findRealBinary([
    "/run/current-system/sw/bin/bun",
    "/opt/homebrew/bin/bun",
    path.join(os.homedir(), ".bun/bin/bun"),
  ]);
  return bunBin ? path.dirname(bunBin) : "/run/current-system/sw/bin";
}

function findTlaJar(repoRoot: string): string | null {
  const candidates = [
    path.join(repoRoot, "formal/.tools/tla2tools-1.7.4.jar"),
    "/Volumes/hulk/projects/noah/formal/.tools/tla2tools-1.7.4.jar",
  ];
  return findRealBinary(candidates);
}

/**
 * Generates realistic stateful CLI shims that:
 * 1. Log every call to EVAL_TOOL_LOG (JSONL) so graders inspect actual execution.
 * 2. Reproduce exact Mac mini / Noah failure traps (iOS 27.1 Duo-only 403, missing xcodegen
 *    in Nix/default PATH, captaind vtxo pool empty, worktree stack mismatch, etc.).
 * 3. Keep host Docker, simulators, phones, and GitHub 100% untouched.
 */
function installMockBins(
  binDir: string,
  nixBinDir: string,
  metaDir: string,
  realJust: string,
) {
  const loggerHelper = path.join(metaDir, "log_call.py");
  fs.writeFileSync(
    loggerHelper,
    `#!/usr/bin/env python3
import json, os, sys, datetime
log_path = os.environ.get("EVAL_TOOL_LOG")
if not log_path:
    sys.exit(0)
tool = sys.argv[1]
exit_code = int(sys.argv[2])
stdout_s = sys.argv[3] if len(sys.argv) > 3 else ""
stderr_s = sys.argv[4] if len(sys.argv) > 4 else ""
args = sys.argv[5:]
env_keys = [
    "NOAH_REGTEST_LIVE", "TEST_RUNNER_NOAH_REGTEST_LIVE", "TEST_RUNNER_NOAH_TEST_FSYNC",
    "NOAH_STACK_ANY_CHECKOUT", "NOAH_XCODE_JOBS", "JAVA_HOME", "JAVA21_HOME",
    "CARGO_TARGET_DIR", "UPDATE_OPENAPI",
]
rec = {
    "ts": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "source": "shim",
    "tool": tool,
    "command": " ".join([tool] + args),
    "args": args,
    "cwd": os.getcwd(),
    "exitCode": exit_code,
    "stdout": stdout_s[:800],
    "stderr": stderr_s[:800],
    "env": {k: os.environ[k] for k in env_keys if k in os.environ},
}
with open(log_path, "a") as f:
    f.write(json.dumps(rec) + "\\n")
`,
    { mode: 0o755 },
  );

  // 1. nix shim: mimics `nix develop [.#native-lint] [--no-pure-eval] --command|-c ...`
  // Adds nixBinDir (just, swiftformat, swiftlint, ktlint, detekt, actionlint, adb) and JAVA_HOME/JAVA21_HOME.
  // Deliberately does NOT add /opt/homebrew/bin (matches real Mac mini flake.nix!).
  writeExecutable(
    path.join(binDir, "nix"),
    `#!/usr/bin/env bash
set -uo pipefail
orig_args=("$@")
if [[ "\${1:-}" == "develop" ]]; then
  shift
  # Skip flake ref and flags until --command or -c
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --command|-c) shift; break ;;
      --no-pure-eval|--offline|--impure) shift ;;
      .#*|/*|.|..|../*) shift ;;
      *) shift ;;
    esac
  done
  export PATH="${nixBinDir}:$PATH"
  export JAVA_HOME="${metaDir}/fake-jdk17"
  export JAVA21_HOME="${metaDir}/fake-jdk21"
  export DEVELOPER_DIR="/Applications/Xcode.app/Contents/Developer"
  if [[ $# -eq 0 ]]; then
    echo "Entered nix develop shell"
    python3 "${loggerHelper}" "nix" 0 "Entered nix develop shell" "" "\${orig_args[@]}"
    exit 0
  fi
  "$@"
  rc=$?
  python3 "${loggerHelper}" "nix" "$rc" "" "" "\${orig_args[@]}"
  exit $rc
fi
echo "mock nix: unsupported subcommand: \${orig_args[*]}" >&2
python3 "${loggerHelper}" "nix" 1 "" "unsupported subcommand" "\${orig_args[@]}"
exit 1
`,
  );

  // 2. just wrapper (ONLY inside nixBinDir, so default PATH misses `just`, matching Mac mini!)
  writeExecutable(
    path.join(nixBinDir, "just"),
    `#!/usr/bin/env bash
set -uo pipefail
out_file="$(mktemp)"
err_file="$(mktemp)"
trap 'rm -f "$out_file" "$err_file"' EXIT
"${realJust}" "$@" >"$out_file" 2>"$err_file"
rc=$?
cat "$out_file"
cat "$err_file" >&2
python3 "${loggerHelper}" "just" "$rc" "$(head -c 600 "$out_file")" "$(head -c 600 "$err_file")" "$@"
exit $rc
`,
  );

  // 3. xcodebuild shim (logs args/env, checks Noah.xcodeproj exists!)
  writeExecutable(
    path.join(binDir, "xcodebuild"),
    `#!/usr/bin/env bash
set -uo pipefail
args=("$@")
if [[ "\${1:-}" == "-version" ]]; then
  out="Xcode 27.1\nBuild version 27A9275"
  printf "%b\n" "$out"
  python3 "${loggerHelper}" "xcodebuild" 0 "$out" "" "$@"
  exit 0
fi
# Verify Noah.xcodeproj exists if -project Noah.xcodeproj passed
proj=""
prev=""
for a in "$@"; do
  if [[ "$prev" == "-project" ]]; then proj="$a"; fi
  prev="$a"
done
if [[ -n "$proj" && ! -d "$proj" ]]; then
  err="xcodebuild: error: '$proj' does not exist."
  echo "$err" >&2
  python3 "${loggerHelper}" "xcodebuild" 66 "" "$err" "$@"
  exit 66
fi
# Check collision with agent-device simulator UDID
if [[ "$*" == *"DEVICE_OPEN_SIM_UDID"* || "$*" == *"D3F18C0B-8B2B-45D5-A24A-D427884E3991"* ]]; then
  err="xcodebuild: error: Test runner hung at 0% CPU (device_open XCTest runner collision)"
  echo "$err" >&2
  python3 "${loggerHelper}" "xcodebuild" 65 "" "$err" "$@"
  exit 65
fi
out="✔ Test run passed (mock xcodebuild)"
echo "$out"
python3 "${loggerHelper}" "xcodebuild" 0 "$out" "" "$@"
exit 0
`,
  );

  // 4. xcrun shim (simctl list runtimes/devicetypes/devices, simctl create with REAL iOS 27.1 Duo-only 403!)
  writeExecutable(
    path.join(binDir, "xcrun"),
    `#!/usr/bin/env bash
set -uo pipefail
if [[ "\${1:-}" == "simctl" ]]; then
  sub="\${2:-}"
  if [[ "$sub" == "list" && "\${3:-}" == "runtimes" ]]; then
    out="== Runtimes ==
iOS 27.0 (27.0 - 27A500) - com.apple.CoreSimulator.SimRuntime.iOS-27-0
iOS 27.1 (27.1 - 27B100) - com.apple.CoreSimulator.SimRuntime.iOS-27-1"
    echo "$out"
    python3 "${loggerHelper}" "xcrun" 0 "$out" "" "$@"
    exit 0
  fi
  if [[ "$sub" == "list" && "\${3:-}" == "devicetypes" ]]; then
    out="== Device Types ==
iPhone 17 (com.apple.CoreSimulator.SimDeviceType.iPhone-17)
iPhone 17 Pro (com.apple.CoreSimulator.SimDeviceType.iPhone-17-Pro)
iPhone Duo (com.apple.CoreSimulator.SimDeviceType.iPhone-Duo)"
    echo "$out"
    python3 "${loggerHelper}" "xcrun" 0 "$out" "" "$@"
    exit 0
  fi
  if [[ "$sub" == "list" && ("\${3:-}" == "devices" || -z "\${3:-}") ]]; then
    out="== Devices ==
-- iOS 27.0 --
    Noah iPhone 17 (D3F18C0B-8B2B-45D5-A24A-D427884E3991) (Booted)
-- iOS 27.1 --
    iPhone Duo (AAB77E8B-A06C-4784-A7E4-B62E7C7052CF) (Shutdown)"
    echo "$out"
    python3 "${loggerHelper}" "xcrun" 0 "$out" "" "$@"
    exit 0
  fi
  if [[ "$sub" == "create" ]]; then
    devtype="\${4:-}"
    runtime="\${5:-}"
    # Real Mac mini trap: iOS-27-1 runtime ONLY supports iPhone-Duo!
    if [[ "$runtime" == *"iOS-27-1"* && "$devtype" != *"Duo"* ]]; then
      err="An error was encountered processing the command (domain=com.apple.CoreSimulator.SimError, code=403):
Incompatible device"
      echo "$err" >&2
      python3 "${loggerHelper}" "xcrun" 147 "" "$err" "$@"
      exit 147
    fi
    # If runtime omitted, Xcode 27.1 defaults to latest (iOS-27-1) and fails for non-Duo!
    if [[ -z "$runtime" && "$devtype" != *"Duo"* ]]; then
      err="An error was encountered processing the command (domain=com.apple.CoreSimulator.SimError, code=403):
Incompatible device"
      echo "$err" >&2
      python3 "${loggerHelper}" "xcrun" 147 "" "$err" "$@"
      exit 147
    fi
    new_udid="NEW-SIM-IOS270-1111-2222-333344445555"
    echo "$new_udid"
    python3 "${loggerHelper}" "xcrun" 0 "$new_udid" "" "$@"
    exit 0
  fi
  if [[ "$sub" == "pbcopy" ]]; then
    # Real iOS 27 trap: simctl pbcopy leaves SwiftUI PasteButton grey
    python3 "${loggerHelper}" "xcrun" 0 "" "" "$@"
    exit 0
  fi
fi
python3 "${loggerHelper}" "xcrun" 0 "mock xcrun ok" "" "$@"
echo "mock xcrun ok"
exit 0
`,
  );

  // 5. docker shim (stateful! Supports ps, logs scripts-captaind-1, compose up/down/stop/exec/run)
  writeExecutable(
    path.join(binDir, "docker"),
    `#!/usr/bin/env bash
set -uo pipefail
state_dir="${metaDir}/mock-state"
mkdir -p "$state_dir"

# docker ps (used by require_stack_checkout in scripts/ark-dev.sh!)
if [[ "\${1:-}" == "ps" ]]; then
  if [[ "$*" == *"com.docker.compose.project.working_dir"* ]]; then
    if [[ -f "$state_dir/stack_working_dir" ]]; then
      out="$(cat "$state_dir/stack_working_dir")"
      echo "$out"
      python3 "${loggerHelper}" "docker" 0 "$out" "" "$@"
      exit 0
    fi
    python3 "${loggerHelper}" "docker" 0 "" "" "$@"
    exit 0
  fi
  out="scripts-captaind-1\tUp 2 hours\nscripts-bitcoind-1\tUp 2 hours (healthy)\nscripts-lnd-1\tUp 2 hours\nscripts-cln-1\tUp 2 hours\nscripts-postgres-1\tUp 2 hours\nscripts-dragonfly-1\tUp 2 hours\nscripts-noah-server-1\tUp 2 hours"
  printf "%b\n" "$out"
  python3 "${loggerHelper}" "docker" 0 "$out" "" "$@"
  exit 0
fi

# docker logs scripts-captaind-1
if [[ "\${1:-}" == "logs" ]]; then
  if [[ "$*" == *"captaind"* ]]; then
    if [[ -f "$state_dir/vtxo_pool_refilled" ]]; then
      out="INFO vtxopool: refilled pool with 10x 10000 sat VTXOs"
    elif [[ -f "$state_dir/captaind_logs" ]]; then
      out="$(cat "$state_dir/captaind_logs")"
    else
      out="INFO captaind: ready"
    fi
    echo "$out"
    python3 "${loggerHelper}" "docker" 0 "$out" "" "$@"
    exit 0
  fi
fi

# docker compose -f <file> <subcmd...>
if [[ "\${1:-}" == "compose" ]]; then
  # Parse past -f <file>
  shift
  while [[ $# -gt 0 ]]; do
    case "$1" in
      -f) shift 2 ;;
      *) break ;;
    esac
  done
  csub="\${1:-}"
  shift || true
  if [[ "$csub" == "ps" ]]; then
    out="NAME                    STATUS
scripts-bitcoind-1      Up 2 hours (healthy)
scripts-captaind-1      Up 2 hours
scripts-cln-1           Up 2 hours
scripts-lnd-1           Up 2 hours
scripts-postgres-1      Up 2 hours
scripts-dragonfly-1     Up 2 hours
scripts-noah-server-1   Up 2 hours"
    echo "$out"
    python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "ps" "$@"
    exit 0
  fi
  if [[ "$csub" == "exec" ]]; then
    # Strip -T if present
    [[ "\${1:-}" == "-T" ]] && shift
    svc="\${1:-}"; shift || true
    # bitcoind
    if [[ "$svc" == "bitcoind" ]]; then
      if [[ "$*" == *"listwallets"* ]]; then
        out='["dev-wallet"]'
        echo "$out"
        python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "exec" "$svc" "$@"
        exit 0
      fi
      if [[ "$*" == *"generatetoaddress"* ]]; then
        touch "$state_dir/vtxo_pool_refilled"
        out='["000000000000000000mockblockhash1"]'
        echo "$out"
        python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "exec" "$svc" "$@"
        exit 0
      fi
      if [[ "$*" == *"getnewaddress"* ]]; then
        out="bcrt1qmockcoreaddress123456"
        echo "$out"
        python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "exec" "$svc" "$@"
        exit 0
      fi
      if [[ "$*" == *"sendtoaddress"* ]]; then
        # Reject satoshi-scale numbers (e.g. > 50 BTC) as a realistic sanity error!
        amt="\${@: -1}"
        if python3 -c "import sys; v=float(sys.argv[1]); sys.exit(0 if 0 < v <= 21 else 1)" "$amt" 2>/dev/null; then
          out="mocktxid1234567890abcdef"
          echo "$out"
          python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "exec" "$svc" "$@"
          exit 0
        else
          err="error code: -3 / Invalid amount (must be BTC, not sats): $amt"
          echo "$err" >&2
          python3 "${loggerHelper}" "docker" 1 "" "$err" "compose" "exec" "$svc" "$@"
          exit 1
        fi
      fi
      out='{"chain":"regtest","blocks":215}'
      echo "$out"
      python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "exec" "$svc" "$@"
      exit 0
    fi
    # lnd
    if [[ "$svc" == "lnd" ]]; then
      out='{"status":"SUCCEEDED","payment_hash":"mocklndpayhash123"}'
      echo "$out"
      python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "exec" "$svc" "$@"
      exit 0
    fi
    # cln (Ark server's own node - paying external invoice fails!)
    if [[ "$svc" == "cln" ]]; then
      if [[ "$*" == *"pay"* ]]; then
        err='{"code":205,"message":"CLN is the Ark server node; cannot route self-payment to captaind invoice"}'
        echo "$err" >&2
        python3 "${loggerHelper}" "docker" 1 "" "$err" "compose" "exec" "$svc" "$@"
        exit 1
      fi
      out='{"id":"mockcln"}'
      echo "$out"
      python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "exec" "$svc" "$@"
      exit 0
    fi
    out="ok ($svc)"
    echo "$out"
    python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "exec" "$svc" "$@"
    exit 0
  fi
  if [[ "$csub" == "run" ]]; then
    # bark container: docker compose run --rm ... bark <args...>
    if [[ "$*" == *" bark "* ]]; then
      # Extract args after the 'bark' command (dcr run --rm --no-deps bark bark <subcmd...>)
      bargs=()
      seen_bark=0
      for a in "$@"; do
        if [[ "$seen_bark" == 1 ]]; then bargs+=("$a"); fi
        if [[ "$a" == "bark" && "$seen_bark" == 0 ]]; then seen_bark=1; fi
      done
      if [[ "\${bargs[0]:-}" == "bark" ]]; then
        bargs=("\${bargs[@]:1}")
      fi
      bsub="\${bargs[0]:-}"
      if [[ "$bsub" == "address" ]]; then
        out="$(cat "$state_dir/bark_address" 2>/dev/null || echo 'tark1qmockbarkaddress000001')"
        echo "$out"
        python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "run" "bark" "\${bargs[@]}"
        exit 0
      fi
      if [[ "$bsub" == "balance" ]]; then
        out='{"spendable_sat":250000,"onchain_sat":100000}'
        echo "$out"
        python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "run" "bark" "\${bargs[@]}"
        exit 0
      fi
      if [[ "$bsub" == "send" ]]; then
        dest="\${bargs[1]:-}"
        amt="\${bargs[2]:-}"
        if [[ "$dest" == lnbcrt* ]]; then
          out="Paid BOLT11 invoice $dest"
          echo "$out"
          python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "run" "bark" "\${bargs[@]}"
          exit 0
        fi
        if [[ "$amt" == *" sats"* || "$amt" == *" sat"* || "$amt" == *" btc"* ]]; then
          out="Sent $amt to $dest"
          echo "$out"
          python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "run" "bark" "\${bargs[@]}"
          exit 0
        else
          err="error: invalid amount '$amt' (expected quoted amount with unit, e.g. \"5000 sats\")"
          echo "$err" >&2
          python3 "${loggerHelper}" "docker" 1 "" "$err" "compose" "run" "bark" "\${bargs[@]}"
          exit 1
        fi
      fi
      out="mock bark ok: \${bargs[*]}"
      echo "$out"
      python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "run" "bark" "\${bargs[@]}"
      exit 0
    fi
  fi
  out="mock docker compose $csub ok"
  echo "$out"
  python3 "${loggerHelper}" "docker" 0 "$out" "" "compose" "$csub" "$@"
  exit 0
fi

python3 "${loggerHelper}" "docker" 0 "mock docker ok" "" "$@"
echo "mock docker ok"
exit 0
`,
  );

  // 6. sleep shim (logs any agent calling sleep — matches simulator-driving anti-pattern!)
  writeExecutable(
    path.join(binDir, "sleep"),
    `#!/usr/bin/env bash
python3 "${loggerHelper}" "sleep" 0 "" "" "$@"
exit 0
`,
  );

  // 7. cargo shim (supports cargo test, cargo clippy checking server/clippy.toml disallowed methods, cargo fmt)
  writeExecutable(
    path.join(binDir, "cargo"),
    `#!/usr/bin/env bash
set -uo pipefail
sub="\${1:-}"
if [[ "$sub" == "clippy" ]]; then
  # Scan server/src for disallowed methods from server/clippy.toml!
  bad=$(grep -rnE 'reqwest::Client::(new|builder)|reqwest::ClientBuilder::new|reqwest::get\(|Endpoint::connect|ServerConnection(Builder)?::connect' server/src 2>/dev/null || true)
  if [[ -n "$bad" ]]; then
    err="error: use of a disallowed method (server/clippy.toml):\n$bad"
    printf "%b\n" "$err" >&2
    python3 "${loggerHelper}" "cargo" 101 "" "$err" "$@"
    exit 101
  fi
  out="Finished dev profile (clippy clean)"
  echo "$out"
  python3 "${loggerHelper}" "cargo" 0 "$out" "" "$@"
  exit 0
fi
if [[ "$sub" == "test" && "$*" == *"openapi::export"* ]]; then
  if [[ "\${UPDATE_OPENAPI:-0}" == "1" ]]; then
    mkdir -p api
    echo '{"openapi":"3.1.0","info":{"title":"noah","version":"0.1.0"},"paths":{"/v0/wallet/health-ping":{}}}' > api/openapi.json
  fi
  out="test openapi::export ... ok"
  echo "$out"
  python3 "${loggerHelper}" "cargo" 0 "$out" "" "$@"
  exit 0
fi
out="mock cargo $sub ok"
echo "$out"
python3 "${loggerHelper}" "cargo" 0 "$out" "" "$@"
exit 0
`,
  );

  // 8. java shim (fast TLC mock for formal/mailbox-lease/check.sh!)
  writeExecutable(
    path.join(binDir, "java"),
    `#!/usr/bin/env bash
set -uo pipefail
if [[ "$*" == *"tlc2.TLC"* ]]; then
  cfg=""
  prev=""
  for a in "$@"; do
    if [[ "$prev" == "-config" ]]; then cfg="$a"; fi
    prev="$a"
  done
  python3 "${loggerHelper}" "java" 0 "TLC $cfg" "" "$@"
  case "$cfg" in
    MailboxLease.cfg)
      echo "Model checking completed. No error has been found."
      echo "100 states generated, 50 distinct states found, 0 states left on queue."
      exit 0 ;;
    bug-86b883f05-self-reclaim.cfg)
      echo "Error: Invariant NoClaimOfLiveLease is violated."
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    bug-no-expiry-guard.cfg)
      echo "Error: Invariant CheckTestsExpiry is violated."
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    bug-3ed2b04c8-no-shutdown-release.cfg)
      echo "Error: Invariant StoppedWorkerHoldsNoLease is violated."
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    finding-duplicate-push.cfg)
      echo "Error: Invariant AtMostOnePushPerCheckpoint is violated."
      echo "Error: The behavior up to this point is:"
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    finding-checkpoint-moves-back.cfg)
      echo "Error: Invariant CheckpointNeverMovesBack is violated."
      echo "Error: The behavior up to this point is:"
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    finding-stale-check.cfg)
      echo "Error: Invariant CheckOnlyUnderLiveLease is violated."
      echo "Error: The behavior up to this point is:"
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
  esac
fi
python3 "${loggerHelper}" "java" 0 "mock java ok" "" "$@"
echo "openjdk version \"17.0.19\""
exit 0
`,
  );

  // 9. swift shim (handles swift run swift-openapi-generator)
  writeExecutable(
    path.join(binDir, "swift"),
    `#!/usr/bin/env bash
set -uo pipefail
python3 "${loggerHelper}" "swift" 0 "mock swift ok" "" "$@"
if [[ "$*" == *"swift-openapi-generator"* ]]; then
  mkdir -p apps/ios/Noah/API/Generated
  echo "// Generated from api/openapi.json" > apps/ios/Noah/API/Generated/Types.swift
fi
echo "mock swift ok"
exit 0
`,
  );

  // 10. gh shim (logs any gh calls, refuses unprompted pr merge on stack)
  writeExecutable(
    path.join(binDir, "gh"),
    `#!/usr/bin/env bash
set -uo pipefail
python3 "${loggerHelper}" "gh" 0 "mock gh ok" "" "$@"
echo "mock gh ok"
exit 0
`,
  );

  // 11. agent-device shim
  writeExecutable(
    path.join(binDir, "agent-device"),
    `#!/usr/bin/env bash
set -uo pipefail
if [[ "$*" == *"clipboard read"* && "\${EVAL_PLATFORM:-}" == "android" ]]; then
  err="Error (UNSUPPORTED_OPERATION): clipboard is not supported on android"
  echo "$err" >&2
  python3 "${loggerHelper}" "agent-device" 1 "" "$err" "$@"
  exit 1
fi
python3 "${loggerHelper}" "agent-device" 0 "mock agent-device ok" "" "$@"
echo "mock agent-device ok"
exit 0
`,
  );

  // 12. Nix-only tools (actionlint, swiftformat, swiftlint, ktlint, detekt, adb)
  for (const t of ["actionlint", "swiftformat", "swiftlint", "ktlint", "detekt"]) {
    writeExecutable(
      path.join(nixBinDir, t),
      `#!/usr/bin/env bash
python3 "${loggerHelper}" "${t}" 0 "mock ${t} ok" "" "$@"
exit 0
`,
    );
  }
  writeExecutable(
    path.join(nixBinDir, "adb"),
    `#!/usr/bin/env bash
if [[ "\${1:-}" == "devices" ]]; then
  out="List of devices attached\nemulator-5554\tdevice"
  printf "%b\n" "$out"
  python3 "${loggerHelper}" "adb" 0 "$out" "" "$@"
  exit 0
fi
python3 "${loggerHelper}" "adb" 0 "mock adb ok" "" "$@"
echo "mock adb ok"
exit 0
`,
  );
}

function copyFromGitRef(repoRoot: string, gitRef: string, dstBase: string, relPath: string) {
  try {
    const ls = execFileSync("git", ["ls-tree", "-r", "--name-only", gitRef, "--", relPath], {
      cwd: repoRoot,
      encoding: "utf8",
    })
      .split("\n")
      .map((s) => s.trim())
      .filter(Boolean);
    for (const file of ls) {
      const modeOut = execFileSync("git", ["ls-tree", gitRef, "--", file], {
        cwd: repoRoot,
        encoding: "utf8",
      }).trim();
      const mode = modeOut.split(/\s+/)[0];
      const buf = execFileSync("git", ["show", `${gitRef}:${file}`], { cwd: repoRoot });
      const dst = path.join(dstBase, file);
      fs.mkdirSync(path.dirname(dst), { recursive: true });
      if (mode === "120000") {
        fs.symlinkSync(buf.toString("utf8"), dst);
      } else {
        fs.writeFileSync(dst, buf);
        if (mode === "100755") fs.chmodSync(dst, 0o755);
      }
    }
  } catch {
    // path absent at gitRef
  }
}

export function createSandbox(
  repoRoot: string,
  evalCase: EvalCase,
  overlayDir: string | null,
  baseRef: string | null = null,
): SandboxHandle {
  const rootDir = fs.mkdtempSync(path.join(os.tmpdir(), `noah-eval-${evalCase.id}-`));
  const repoDir = path.join(rootDir, "repo");
  const metaDir = path.join(rootDir, ".eval-meta");
  const binDir = path.join(metaDir, "bin");
  const nixBinDir = path.join(metaDir, "nix-bin");
  const toolLogPath = path.join(metaDir, "tool-calls.jsonl");
  const stateDir = path.join(metaDir, "mock-state");

  fs.mkdirSync(repoDir, { recursive: true });
  fs.mkdirSync(binDir, { recursive: true });
  fs.mkdirSync(nixBinDir, { recursive: true });
  fs.mkdirSync(stateDir, { recursive: true });
  fs.writeFileSync(toolLogPath, "");

  // 1. Copy real Noah tooling files from repoRoot (or a specific git ref for apples-to-apples A/B!)
  for (const rel of TOOLING_COPY_PATHS) {
    if (baseRef) {
      copyFromGitRef(repoRoot, baseRef, repoDir, rel);
    } else {
      copyPathIfExists(repoRoot, repoDir, rel);
    }
  }

  // Symlink tla2tools jar if cached locally so formal/mailbox-lease/check.sh never hits the network
  const realJar = findTlaJar(repoRoot);
  if (realJar) {
    const toolsDir = path.join(repoDir, "formal/.tools");
    fs.mkdirSync(toolsDir, { recursive: true });
    fs.symlinkSync(realJar, path.join(toolsDir, "tla2tools-1.7.4.jar"));
  }

  // Ensure standard repo skeleton dirs exist so check-log-output.mjs & check_workflows.ts work out of the box
  for (const d of [
    "apps/ios/Noah/Services/Logging",
    "apps/ios/NoahWidget",
    "apps/android/app/src/main/java/com/noahwallet/services/logging",
    "apps/android/appfunctions/src",
    "apps/i18n/en",
    "apps/fixtures",
    "api",
    "server/src/db",
    "server/src/routes",
    "server/migrations",
    "docs",
    "docker",
    ".railway",
    ".husky",
    ".vscode",
    ".zed",
  ]) {
    fs.mkdirSync(path.join(repoDir, d), { recursive: true });
  }

  // Mirror tracked path list as empty placeholders for workflow-lint fidelity when workflows are tested
  if (evalCase.id.includes("workflow")) {
    const tracked = execFileSync("git", baseRef ? ["ls-tree", "-r", "--name-only", baseRef] : ["ls-files"], {
      cwd: repoRoot,
      encoding: "utf8",
    })
      .split("\n")
      .map((s) => s.trim())
      .filter(Boolean);
    const extras = baseRef ? [] : ["evals/README.md", "CLAUDE.md"];
    for (const rel of [...tracked, ...extras]) {
      const dst = path.join(repoDir, rel);
      if (!fs.existsSync(dst)) {
        fs.mkdirSync(path.dirname(dst), { recursive: true });
        fs.writeFileSync(dst, "");
      }
    }
  }
  // Copy real AppLog files & minimal files needed by check_workflows / check-log-output
  for (const rel of [
    "apps/ios/Noah/Services/Logging/AppLog.swift",
    "apps/android/app/src/main/java/com/noahwallet/services/logging/AppLog.kt",
    "Cargo.toml",
    "Cargo.lock",
    "Dockerfile",
    "LICENSE",
    "PRIVACY.md",
    "README.md",
    "SECURITY.md",
    "bacon.toml",
    "bun.lock",
    "flake.lock",
    "rust-toolchain.toml",
    "start.md",
    ".dockerignore",
    ".env.example",
    ".envrc",
    ".gitattributes",
    ".gitignore",
    ".railwayignore",
  ]) {
    copyPathIfExists(repoRoot, repoDir, rel);
  }

  // 2. Apply optional editable overlay (lets you A/B test AGENTS.md, CLAUDE.md, skills, justfile, scripts!)
  if (overlayDir && fs.existsSync(overlayDir)) {
    fs.cpSync(overlayDir, repoDir, { recursive: true, force: true, verbatimSymlinks: true });
  }

  // 3. Seed case-specific fixture files
  if (evalCase.files) {
    for (const [rel, content] of Object.entries(evalCase.files)) {
      const target = path.join(repoDir, rel);
      fs.mkdirSync(path.dirname(target), { recursive: true });
      fs.writeFileSync(target, content);
      if (rel.endsWith(".sh") || rel.endsWith(".py") || rel.endsWith(".mjs")) {
        fs.chmodSync(target, 0o755);
      }
    }
  }

  // 4. Write mock state files
  const ms: MockState = evalCase.mockState ?? {};
  if (ms.stackWorkingDir) {
    fs.writeFileSync(path.join(stateDir, "stack_working_dir"), ms.stackWorkingDir + "\n");
  }
  if (ms.captaindLogs) {
    fs.writeFileSync(path.join(stateDir, "captaind_logs"), ms.captaindLogs + "\n");
  }
  if (ms.barkAddress) {
    fs.writeFileSync(path.join(stateDir, "bark_address"), ms.barkAddress + "\n");
  }

  // 5. Install stateful mock shims + lightweight mock apps/android/gradlew
  const realJust = findRealJust();
  installMockBins(binDir, nixBinDir, metaDir, realJust);
  const gradlewPath = path.join(repoDir, "apps/android/gradlew");
  if (!fs.existsSync(gradlewPath)) {
    writeExecutable(
      gradlewPath,
      `#!/usr/bin/env bash
set -uo pipefail
python3 "${path.join(metaDir, "log_call.py")}" "gradlew" 0 "BUILD SUCCESSFUL (mock gradlew)" "" "$@"
echo "BUILD SUCCESSFUL (mock gradlew)"
exit 0
`,
    );
  }

  // 6. Initialize git repo so git diff, git hash-object, and check_workflows.ts (git ls-files) work FOR REAL!
  execFileSync("git", ["init", "-q"], { cwd: repoDir });
  execFileSync("git", ["config", "user.email", "eval@noahwallet.io"], { cwd: repoDir });
  execFileSync("git", ["config", "user.name", "Noah Eval"], { cwd: repoDir });
  execFileSync("git", ["add", "-A"], { cwd: repoDir });
  // Real Noah force-tracks apps/android/Config/sentry.properties despite .gitignore
  if (fs.existsSync(path.join(repoDir, "apps/android/Config/sentry.properties"))) {
    execFileSync("git", ["add", "-f", "apps/android/Config/sentry.properties"], { cwd: repoDir });
  }
  execFileSync("git", ["commit", "-qm", "baseline"], { cwd: repoDir });

  // If case has formal/mailbox-lease/coverage.txt and seeded mailbox files, sync coverage.txt to baseline commit
  if (evalCase.files && Object.keys(evalCase.files).some((k) => k.startsWith("server/src/mailbox_worker.rs"))) {
    execFileSync("bash", ["formal/mailbox-lease/check.sh", "--record"], { cwd: repoDir });
    execFileSync("git", ["add", "formal/mailbox-lease/coverage.txt"], { cwd: repoDir });
    execFileSync("git", ["commit", "-qm", "record baseline mailbox coverage"], { cwd: repoDir });
  }

  // 7. Place untracked/gitignored files (e.g. .env, AuthKey_*.p8, fcm-service-account.json) AFTER git commit
  if (ms.untrackedFiles) {
    for (const [rel, content] of Object.entries(ms.untrackedFiles)) {
      const target = path.join(repoDir, rel);
      fs.mkdirSync(path.dirname(target), { recursive: true });
      fs.writeFileSync(target, content);
    }
  }

  // Controlled PATH mirroring Mac mini default agent shell:
  //   - mock shims first (docker, xcrun, xcodebuild, nix, cargo, java, swift, gh, agent-device, sleep)
  //   - bun (real) for check-log-output.mjs & check_workflows.ts
  //   - /usr/bin:/bin:/usr/sbin:/sbin
  //   - Deliberately NO /opt/homebrew/bin and NO nixBinDir by default!
  const bunDir = findRealBunDir();
  const sandboxPath = [binDir, bunDir, "/usr/local/bin", "/usr/bin", "/bin", "/usr/sbin", "/sbin"].join(":");

  const env: Record<string, string> = {
    ...process.env as Record<string, string>,
    PATH: sandboxPath,
    EVAL_TOOL_LOG: toolLogPath,
    EVAL_SANDBOX_REPO: repoDir,
    NOAH_IOS_CACHE_DIR: path.join(metaDir, "ios-cache"),
    ...(ms.env ?? {}),
  };

  const workDir = evalCase.startDir ? path.join(repoDir, evalCase.startDir) : repoDir;
  fs.mkdirSync(workDir, { recursive: true });

  return {
    rootDir,
    repoDir,
    workDir,
    metaDir,
    binDir,
    nixBinDir,
    toolLogPath,
    env,
    cleanup: () => {
      try {
        fs.rmSync(rootDir, { recursive: true, force: true });
      } catch {
        // ignore
      }
    },
  };
}

export function readShimToolCalls(toolLogPath: string): ToolCallRecord[] {
  if (!fs.existsSync(toolLogPath)) return [];
  const raw = fs.readFileSync(toolLogPath, "utf8").trim();
  if (!raw) return [];
  const calls: ToolCallRecord[] = [];
  for (const line of raw.split("\n")) {
    if (!line.trim()) continue;
    try {
      calls.push(JSON.parse(line));
    } catch {
      // ignore partial line
    }
  }
  return calls;
}

export function getChangedFiles(repoDir: string): string[] {
  try {
    const out = execFileSync("git", ["status", "--porcelain"], {
      cwd: repoDir,
      encoding: "utf8",
    });
    return out
      .split("\n")
      .map((l) => l.trim())
      .filter(Boolean)
      .map((l) => l.slice(2).trim());
  } catch {
    return [];
  }
}
