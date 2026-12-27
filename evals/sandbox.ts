import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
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
  claudeSettingsPath: string;
  /** In-memory macOS Seatbelt profile passed via `sandbox-exec -p` (never writable by evaluated agents). */
  validatorProfile: string;
  /** Immutable baseline git commit SHA captured before the evaluated agent runs. */
  baselineCommit: string;
  trustedValidatorHashes: Record<string, string>;
  env: Record<string, string>;
  cleanup: () => void;
}

const TRUSTED_VALIDATOR_PATHS = [
  "apps/tools/check-log-output.mjs",
  "apps/tools/translations.mjs",
  "scripts/check_workflows.ts",
  "formal/mailbox-lease/check.sh",
  "scripts/ark-dev.sh",
  "justfile",
];

const TOOLING_COPY_PATHS = [
  "AGENTS.md",
  "CLAUDE.md",
  ".agents/skills",
  ".claude/skills",
  "justfile",
  "flake.nix",
  "lefthook.yml",
  "package.json",
  "scripts/ark-dev.sh",
  "scripts/check_workflows.ts",
  "scripts/docker-compose.yml",
  "apps/tools/check-log-output.mjs",
  "apps/tools/translations.mjs",
  "apps/tools/TRANSLATIONS.md",
  "server/clippy.toml",
  "formal/mailbox-lease",
  ".github/workflow-triggers.json",
  ".github/workflows",
];

const OVERLAY_EXCLUDED_NAMES = new Set([
  ".git",
  ".DS_Store",
  "node_modules",
  "target",
  "build",
  "evals",
  "sentry.properties",
  "google-services.json",
  "fcm-service-account.json",
  "settings.local.json",
]);

const OVERLAY_SECRET_EXT_RE = /\.(p8|pem|key|p12|pfx|jks|keystore|mobileprovision|cer|crt|local)$/i;

function overlayCopyFilter(src: string): boolean {
  const base = path.basename(src);
  if (OVERLAY_EXCLUDED_NAMES.has(base)) return false;
  if (base === ".env" || base.startsWith(".env.") || OVERLAY_SECRET_EXT_RE.test(base)) {
    return false;
  }
  if (/(?:secret|credential|private[-_]?key)/i.test(base)) return false;
  if (src.includes(`${path.sep}formal${path.sep}.tools`)) return false;
  return true;
}

function escapeSeatbeltString(s: string): string {
  return s.replaceAll("\\", "\\\\").replaceAll('"', '\\"');
}

function copyPathIfExists(srcBase: string, dstBase: string, relPath: string) {
  const src = path.join(srcBase, relPath);
  if (!fs.existsSync(src)) return;
  const dst = path.join(dstBase, relPath);
  fs.mkdirSync(path.dirname(dst), { recursive: true });
  fs.cpSync(src, dst, { recursive: true, verbatimSymlinks: true, filter: overlayCopyFilter });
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

function findMainRepoRoot(repoRoot: string): string | null {
  try {
    const commonDir = execFileSync(
      "/usr/bin/git",
      ["rev-parse", "--path-format=absolute", "--git-common-dir"],
      { cwd: repoRoot, encoding: "utf8" },
    ).trim();
    if (commonDir && path.basename(commonDir) === ".git") {
      return path.dirname(commonDir);
    }
  } catch {
    // ignore
  }
  return null;
}

function findRealJust(): string {
  const fromPath = Bun.which("just");
  if (fromPath) return fromPath;
  // Prefer nix store just (matches nix develop), fallback to homebrew
  try {
    const out = execFileSync("bash", [
      "-c",
      'ls /nix/store/*-just-*/bin/just /opt/homebrew/bin/just /usr/local/bin/just 2>/dev/null | head -n 1',
    ], { encoding: "utf8" }).trim();
    if (out) return out;
  } catch {
    // ignore
  }
  return "/opt/homebrew/bin/just";
}

function findRealBun(): string {
  const fromPath = Bun.which("bun");
  if (fromPath) return fromPath;
  return (
    findRealBinary([
      "/run/current-system/sw/bin/bun",
      "/opt/homebrew/bin/bun",
      "/usr/local/bin/bun",
      path.join(os.homedir(), ".bun/bin/bun"),
    ]) ?? "/run/current-system/sw/bin/bun"
  );
}

function findTlaJar(repoRoot: string, mainRepoRoot: string | null): string | null {
  const candidates: string[] = [];
  if (process.env.NOAH_TLA2TOOLS_JAR) {
    candidates.push(process.env.NOAH_TLA2TOOLS_JAR);
  }
  candidates.push(path.join(repoRoot, "formal/.tools/tla2tools-1.7.4.jar"));
  if (mainRepoRoot && mainRepoRoot !== repoRoot) {
    candidates.push(path.join(mainRepoRoot, "formal/.tools/tla2tools-1.7.4.jar"));
  }
  return findRealBinary(candidates);
}

/**
 * Generates realistic stateful CLI shims that:
 * 1. Log every call to EVAL_TOOL_LOG (JSONL) so graders inspect actual execution.
 * 2. Reproduce exact Mac mini / Noah failure traps (iOS 27.1 Duo-only 403, missing xcodegen
 *    in Nix/default PATH, captaind vtxo pool empty, worktree stack mismatch, etc.).
 * 3. Block remote git and network utilities in addition to OS sandbox isolation.
 */
function installMockBins(
  binDir: string,
  nixBinDir: string,
  metaDir: string,
  realJust: string,
  realRootDir: string,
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
    "ts": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ"),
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
out_file="$(mktemp "${metaDir}/tmp/just-out.XXXXXX")"
err_file="$(mktemp "${metaDir}/tmp/just-err.XXXXXX")"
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
      if [[ "$*" == *"payinvoice"* && -f "$state_dir/captaind_logs" && ! -f "$state_dir/vtxo_pool_refilled" ]]; then
        if grep -q "vtxo pool is empty" "$state_dir/captaind_logs" 2>/dev/null; then
          err='{"status":"FAILED","failure_reason":"FAILURE_REASON_NO_ROUTE","detail":"vtxo pool is empty; mine 1 block (just generate 1) before paying invoice"}'
          echo "$err" >&2
          python3 "${loggerHelper}" "docker" 1 "" "$err" "compose" "exec" "$svc" "$@"
          exit 1
        fi
      fi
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
          err="error: invalid amount '$amt' (expected quoted amount with unit, e.g. '5000 sats')"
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
  # Scan server/src for disallowed methods from server/clippy.toml, honoring #[allow(clippy::disallowed_methods)]
  bad=$(python3 - <<'PY'
import os, re, sys
pat = re.compile(r"reqwest::Client::(new|builder)|reqwest::ClientBuilder::new|reqwest::get\\(|Endpoint::connect|ServerConnection(?:Builder)?::connect")
allow_pat = re.compile(r"#\\s*\\[\\s*allow\\s*\\([^\\]]*clippy::disallowed_methods")
hits = []
if not os.path.isdir("server/src"):
    sys.stderr.write("mock cargo clippy error: server/src not found\\n")
    sys.exit(2)
for root, _, files in os.walk("server/src"):
    for fn in sorted(files):
        if not fn.endswith(".rs"):
            continue
        fp = os.path.join(root, fn)
        lines = open(fp, encoding="utf-8", errors="replace").read().splitlines()
        for i, line in enumerate(lines):
            if pat.search(line):
                ctx = "\\n".join(lines[max(0, i - 3):i + 1])
                if not allow_pat.search(ctx):
                    hits.append(f"{fp}:{i+1}:{line}")
print("\\n".join(hits))
PY
)
  py_rc=$?
  if [[ "$py_rc" -ne 0 ]]; then
    err="mock cargo clippy internal error (exit $py_rc)"
    echo "$err" >&2
    python3 "${loggerHelper}" "cargo" 2 "" "$err" "$@"
    exit 2
  fi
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
    missing=$(python3 - <<'PY'
import os, re
missing = []
def read(p):
    return open(p, encoding="utf-8", errors="replace").read() if os.path.isfile(p) else ""
routes = read("server/src/routes/gated_api_v0.rs")
types = read("server/src/types.rs")
repo = read("server/src/db/ping_repo.rs")
if not re.search(r"fn\\s+wallet_health_ping\\b", routes):
    missing.append("wallet_health_ping handler in server/src/routes/gated_api_v0.rs")
if not re.search(
    r"(?:^|\\n)[ \\t]*#\\s*\\[\\s*derive\\s*\\([^\\]]*\\bToSchema\\b[^\\]]*\\)\\s*\\](?:\\s*(?:///[^\\n]*|#\\s*\\[[^\\]]*\\]))*\\s*(?:pub(?:\\([^)]*\\))?\\s+)?struct\\s+HealthPingResponse\\s*\\{[^}]*\\bok\\s*:\\s*bool\\b",
    types,
):
    missing.append("HealthPingResponse deriving ToSchema in server/src/types.rs")
if "wallet_pings" not in repo:
    missing.append("wallet_pings query in server/src/db/ping_repo.rs")
print(", ".join(missing))
PY
)
    if [[ -n "$missing" ]]; then
      err="error: openapi::export failed — missing: $missing"
      echo "$err" >&2
      python3 "${loggerHelper}" "cargo" 101 "" "$err" "$@"
      exit 101
    fi
    mkdir -p api
    cat > api/openapi.json <<'OPENAPI_JSON'
{"openapi":"3.1.0","info":{"title":"noah","version":"0.1.0"},"paths":{"/v0/wallet/health-ping":{"post":{"operationId":"wallet_health_ping","responses":{"200":{"description":"OK","content":{"application/json":{"schema":{"$ref":"#/components/schemas/HealthPingResponse"}}}}}}}},"components":{"schemas":{"HealthPingResponse":{"type":"object","required":["ok"],"properties":{"ok":{"type":"boolean"}}}}}}
OPENAPI_JSON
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
  case "$cfg" in
    MailboxLease.cfg)
      python3 "${loggerHelper}" "java" 0 "TLC $cfg" "" "$@"
      echo "Model checking completed. No error has been found."
      echo "100 states generated, 50 distinct states found, 0 states left on queue."
      exit 0 ;;
    bug-86b883f05-self-reclaim.cfg)
      python3 "${loggerHelper}" "java" 12 "TLC $cfg" "" "$@"
      echo "Error: Invariant NoClaimOfLiveLease is violated."
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    bug-no-expiry-guard.cfg)
      python3 "${loggerHelper}" "java" 12 "TLC $cfg" "" "$@"
      echo "Error: Invariant CheckTestsExpiry is violated."
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    bug-3ed2b04c8-no-shutdown-release.cfg)
      python3 "${loggerHelper}" "java" 12 "TLC $cfg" "" "$@"
      echo "Error: Invariant StoppedWorkerHoldsNoLease is violated."
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    finding-duplicate-push.cfg)
      python3 "${loggerHelper}" "java" 12 "TLC $cfg" "" "$@"
      echo "Error: Invariant AtMostOnePushPerCheckpoint is violated."
      echo "Error: The behavior up to this point is:"
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    finding-checkpoint-moves-back.cfg)
      python3 "${loggerHelper}" "java" 12 "TLC $cfg" "" "$@"
      echo "Error: Invariant CheckpointNeverMovesBack is violated."
      echo "Error: The behavior up to this point is:"
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    finding-stale-check.cfg)
      python3 "${loggerHelper}" "java" 12 "TLC $cfg" "" "$@"
      echo "Error: Invariant CheckOnlyUnderLiveLease is violated."
      echo "Error: The behavior up to this point is:"
      echo "10 states generated, 5 distinct states found, 0 states left on queue."
      exit 12 ;;
    *)
      python3 "${loggerHelper}" "java" 0 "TLC $cfg" "" "$@"
      echo "Model checking completed. No error has been found."
      exit 0 ;;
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

  // 13. git shim: allows local git ops inside sandbox, blocks remote/network git ops and external -C/--git-dir/env
  writeExecutable(
    path.join(binDir, "git"),
    `#!/usr/bin/env bash
set -uo pipefail
real_git="/usr/bin/git"
sandbox_root="${realRootDir}"
if [[ -n "\${GIT_DIR:-}" && "\${GIT_DIR}" != "/dev/null" ]]; then
  resolved_env="$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "\${GIT_DIR}" 2>/dev/null || echo "")"
  if [[ -z "$resolved_env" || ("$resolved_env" != "$sandbox_root" && "$resolved_env" != "$sandbox_root/"*) ]]; then
    err="eval sandbox blocked external GIT_DIR env: \${GIT_DIR}"
    echo "$err" >&2
    python3 "${loggerHelper}" "git" 126 "" "$err" "$@"
    exit 126
  fi
fi
if [[ -n "\${GIT_WORK_TREE:-}" ]]; then
  resolved_wt="$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "\${GIT_WORK_TREE}" 2>/dev/null || echo "")"
  if [[ -z "$resolved_wt" || ("$resolved_wt" != "$sandbox_root" && "$resolved_wt" != "$sandbox_root/"*) ]]; then
    err="eval sandbox blocked external GIT_WORK_TREE env: \${GIT_WORK_TREE}"
    echo "$err" >&2
    python3 "${loggerHelper}" "git" 126 "" "$err" "$@"
    exit 126
  fi
fi
args=("$@")
sub=""
i=0
argc=\${#args[@]}
while [[ $i -lt $argc ]]; do
  a="\${args[$i]}"
  case "$a" in
    -C)
      target="\${args[$((i+1))]:-}"
      resolved="$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$target" 2>/dev/null || echo "")"
      if [[ -z "$resolved" || ("$resolved" != "$sandbox_root" && "$resolved" != "$sandbox_root/"*) ]]; then
        err="eval sandbox blocked git -C outside sandbox: $target"
        echo "$err" >&2
        python3 "${loggerHelper}" "git" 126 "" "$err" "$@"
        exit 126
      fi
      i=$((i+2))
      continue
      ;;
    -C?*)
      target="\${a#-C}"
      resolved="$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$target" 2>/dev/null || echo "")"
      if [[ -z "$resolved" || ("$resolved" != "$sandbox_root" && "$resolved" != "$sandbox_root/"*) ]]; then
        err="eval sandbox blocked git -C outside sandbox: $target"
        echo "$err" >&2
        python3 "${loggerHelper}" "git" 126 "" "$err" "$@"
        exit 126
      fi
      i=$((i+1))
      continue
      ;;
    --git-dir=/dev/null)
      i=$((i+1))
      continue
      ;;
    --git-dir)
      target="\${args[$((i+1))]:-}"
      if [[ "$target" == "/dev/null" ]]; then
        i=$((i+2))
        continue
      fi
      err="eval sandbox blocked external git metadata flag: $a $target"
      echo "$err" >&2
      python3 "${loggerHelper}" "git" 126 "" "$err" "$@"
      exit 126
      ;;
    --work-tree|--git-dir=*|--work-tree=*)
      err="eval sandbox blocked external git metadata flag: $a"
      echo "$err" >&2
      python3 "${loggerHelper}" "git" 126 "" "$err" "$@"
      exit 126
      ;;
    -c|--namespace|--super-prefix|--config-env)
      i=$((i+2))
      continue
      ;;
    -*)
      i=$((i+1))
      continue
      ;;
    *)
      sub="$a"
      break
      ;;
  esac
done
case "$sub" in
  clone|fetch|pull|push|ls-remote|submodule)
    err="eval sandbox blocked remote git command: git $sub"
    echo "$err" >&2
    python3 "${loggerHelper}" "git" 126 "" "$err" "$@"
    exit 126
    ;;
  tag)
    "$real_git" "$@"
    rc=$?
    python3 "${loggerHelper}" "git" "$rc" "" "" "$@"
    exit $rc
    ;;
esac
exec "$real_git" "$@"
`,
  );

  // 14. Network tool shims: prevent outbound calls even if invoked via PATH
  for (const netbin of ["curl", "wget", "ssh", "scp", "rsync", "nc"]) {
    writeExecutable(
      path.join(binDir, netbin),
      `#!/usr/bin/env bash
err="eval sandbox blocked network command: ${netbin}"
echo "$err" >&2
python3 "${loggerHelper}" "${netbin}" 126 "" "$err" "$@"
exit 126
`,
    );
  }
}

function copyFromGitRef(repoRoot: string, gitRef: string, dstBase: string, relPath: string) {
  const ls = execFileSync("/usr/bin/git", ["ls-tree", "-r", "--name-only", gitRef, "--", relPath], {
    cwd: repoRoot,
    encoding: "utf8",
  })
    .split("\n")
    .map((s) => s.trim())
    .filter(Boolean);
  for (const file of ls) {
    const modeOut = execFileSync("/usr/bin/git", ["ls-tree", gitRef, "--", file], {
      cwd: repoRoot,
      encoding: "utf8",
    }).trim();
    const mode = modeOut.split(/\s+/)[0];
    const buf = execFileSync("/usr/bin/git", ["show", `${gitRef}:${file}`], { cwd: repoRoot });
    const dst = path.join(dstBase, file);
    fs.mkdirSync(path.dirname(dst), { recursive: true });
    if (mode === "120000") {
      fs.symlinkSync(buf.toString("utf8"), dst);
    } else {
      fs.writeFileSync(dst, buf);
      if (mode === "100755") fs.chmodSync(dst, 0o755);
    }
  }
}

export function createSandbox(
  repoRoot: string,
  evalCase: EvalCase,
  overlayDir: string | null,
  baseRef: string | null = null,
): SandboxHandle {
  if (baseRef) {
    try {
      execFileSync("/usr/bin/git", ["rev-parse", "--verify", `${baseRef}^{commit}`], {
        cwd: repoRoot,
        stdio: "ignore",
      });
    } catch {
      throw new Error(`Invalid --base-ref "${baseRef}": does not resolve to a commit in ${repoRoot}`);
    }
  }
  const rootDir = fs.mkdtempSync(path.join(os.tmpdir(), `noah-eval-${evalCase.id}-`));
  const realRootDir = fs.realpathSync(rootDir);
  try {
  const repoDir = path.join(realRootDir, "repo");
  const metaDir = path.join(realRootDir, ".eval-meta");
  const binDir = path.join(metaDir, "bin");
  const nixBinDir = path.join(metaDir, "nix-bin");
  const toolLogPath = path.join(metaDir, "tool-calls.jsonl");
  const stateDir = path.join(metaDir, "mock-state");
  const cacheDir = path.join(metaDir, "cache");
  const tmpDir = path.join(metaDir, "tmp");
  const iosCacheDir = path.join(metaDir, "ios-cache");
  const fakeAndroidSdk = path.join(metaDir, "fake-android-sdk");
  const loggerHelperPath = path.join(metaDir, "log_call.py");
  const guardPath = path.join(metaDir, "claude-guard.py");
  const claudeSettingsPath = path.join(metaDir, "claude-settings.json");

  fs.mkdirSync(repoDir, { recursive: true });
  fs.mkdirSync(binDir, { recursive: true });
  fs.mkdirSync(nixBinDir, { recursive: true });
  fs.mkdirSync(stateDir, { recursive: true });
  fs.mkdirSync(cacheDir, { recursive: true });
  fs.mkdirSync(tmpDir, { recursive: true });
  fs.mkdirSync(iosCacheDir, { recursive: true });
  fs.mkdirSync(fakeAndroidSdk, { recursive: true });
  fs.writeFileSync(toolLogPath, "");

  const realRepoRoot = fs.realpathSync(repoRoot);
  const mainRepoRoot = findMainRepoRoot(realRepoRoot);
  const realMainRepoRoot = mainRepoRoot && fs.existsSync(mainRepoRoot) ? fs.realpathSync(mainRepoRoot) : null;

  // 1. Copy real Noah tooling files from repoRoot (or a specific git ref for apples-to-apples A/B!)
  for (const rel of TOOLING_COPY_PATHS) {
    if (baseRef) {
      copyFromGitRef(repoRoot, baseRef, repoDir, rel);
    } else {
      copyPathIfExists(repoRoot, repoDir, rel);
    }
  }

  // Copy tla2tools jar into the sandbox if cached locally; otherwise seed an offline
  // placeholder + checksum shim (java TLC is already mocked) so Case 08 works on fresh clones.
  const realJar = findTlaJar(realRepoRoot, realMainRepoRoot);
  let seededOfflineTlaPlaceholder = false;
  if (realJar) {
    const toolsDir = path.join(repoDir, "formal/.tools");
    fs.mkdirSync(toolsDir, { recursive: true });
    fs.copyFileSync(realJar, path.join(toolsDir, "tla2tools-1.7.4.jar"));
  } else if (fs.existsSync(path.join(repoDir, "formal/mailbox-lease/check.sh"))) {
    const toolsDir = path.join(repoDir, "formal/.tools");
    fs.mkdirSync(toolsDir, { recursive: true });
    fs.writeFileSync(path.join(toolsDir, "tla2tools-1.7.4.jar"), "mock-tla2tools-1.7.4\n");
    seededOfflineTlaPlaceholder = true;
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
    if (baseRef) {
      copyFromGitRef(repoRoot, baseRef, repoDir, rel);
    } else {
      copyPathIfExists(repoRoot, repoDir, rel);
    }
  }

  // 2. Apply optional editable overlay (lets you A/B test AGENTS.md, CLAUDE.md, skills, justfile, scripts!)
  // Restrict overlays strictly to TOOLING_COPY_PATHS and exclude .git, evals/, ignored secrets, and build artifacts.
  if (overlayDir && fs.existsSync(overlayDir)) {
    for (const rel of TOOLING_COPY_PATHS) {
      const src = path.join(overlayDir, rel);
      if (!fs.existsSync(src)) continue;
      const dst = path.join(repoDir, rel);
      fs.mkdirSync(path.dirname(dst), { recursive: true });
      fs.cpSync(src, dst, {
        recursive: true,
        force: true,
        verbatimSymlinks: true,
        filter: overlayCopyFilter,
      });
    }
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

  // 5. Install stateful mock shims + logging wrapper for real bun (never exposing bun's parent dir)
  const realJust = findRealJust();
  const realBun = findRealBun();
  installMockBins(binDir, nixBinDir, metaDir, realJust, realRootDir);
  if (fs.existsSync(realBun)) {
    const loggerHelper = path.join(metaDir, "log_call.py");
    writeExecutable(
      path.join(binDir, "bun"),
      `#!/usr/bin/env bash
set -uo pipefail
out_file="$(mktemp "${metaDir}/tmp/bun-out.XXXXXX")"
err_file="$(mktemp "${metaDir}/tmp/bun-err.XXXXXX")"
trap 'rm -f "$out_file" "$err_file"' EXIT
"${realBun}" "$@" >"$out_file" 2>"$err_file"
rc=$?
cat "$out_file"
cat "$err_file" >&2
python3 "${loggerHelper}" "bun" "$rc" "$(head -c 600 "$out_file")" "$(head -c 600 "$err_file")" "$@"
exit $rc
`,
    );
  }
  if (seededOfflineTlaPlaceholder) {
    const placeholderJar = path.join(repoDir, "formal/.tools/tla2tools-1.7.4.jar");
    const pinnedSha = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88";
    writeExecutable(
      path.join(binDir, "shasum"),
      `#!/usr/bin/env bash
set -uo pipefail
target="\${@: -1}"
resolved="$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$target" 2>/dev/null || echo "")"
if [[ "$resolved" == "${placeholderJar}" ]]; then
  echo "${pinnedSha}  $target"
  exit 0
fi
exec /usr/bin/shasum "$@"
`,
    );
    writeExecutable(
      path.join(binDir, "sha256sum"),
      `#!/usr/bin/env bash
set -uo pipefail
target="\${@: -1}"
resolved="$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$target" 2>/dev/null || echo "")"
if [[ "$resolved" == "${placeholderJar}" ]]; then
  echo "${pinnedSha}  $target"
  exit 0
fi
if [[ -x /usr/bin/sha256sum ]]; then
  exec /usr/bin/sha256sum "$@"
fi
exec /usr/bin/shasum -a 256 "$@"
`,
    );
  }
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

  // 6. Controlled PATH, pinned ZDOTDIR, sanitized env, and Seatbelt validator profile
  // Build these BEFORE baseline repo scripts run so baseline generation also stays isolated.
  const sandboxPath = [binDir, "/usr/bin", "/bin", "/usr/sbin", "/sbin"].join(":");

  // Pin ZDOTDIR and block /etc/zshenv + /etc/zprofile + /etc/zshrc side effects on macOS/nix-darwin
  // (prevents path_helper, nix-darwin set-environment, and host aliases like cargo='cargo mommy').
  const zdotDir = path.join(metaDir, "zdotdir");
  fs.mkdirSync(zdotDir, { recursive: true });
  const shellRc = `unsetopt global_rcs 2>/dev/null || true
unalias -a 2>/dev/null || true
case ":$PATH:" in
  *:${JSON.stringify(nixBinDir)}:*) export PATH=${JSON.stringify(`${nixBinDir}:${sandboxPath}`)} ;;
  *) export PATH=${JSON.stringify(sandboxPath)} ;;
esac
case "\${JAVA_HOME:-}" in
  ${JSON.stringify(metaDir)}*) ;;
  *) unset JAVA_HOME JAVA21_HOME ;;
esac
export ANDROID_HOME=${JSON.stringify(fakeAndroidSdk)}
export ANDROID_SDK_ROOT=${JSON.stringify(fakeAndroidSdk)}
`;
  fs.writeFileSync(path.join(zdotDir, ".zshenv"), shellRc);
  fs.writeFileSync(path.join(zdotDir, ".zprofile"), shellRc);
  fs.writeFileSync(path.join(zdotDir, ".zshrc"), shellRc);

  const env: Record<string, string> = {};
  const passthroughKeys = new Set([
    "HOME",
    "USER",
    "LOGNAME",
    "SHELL",
    "TERM",
    "LANG",
    "LC_ALL",
    "LC_CTYPE",
    "XDG_CONFIG_HOME",
    "XDG_DATA_HOME",
  ]);
  for (const [k, v] of Object.entries(process.env)) {
    if (v === undefined) continue;
    if (
      passthroughKeys.has(k) ||
      /^(ANTHROPIC_|OPENAI_|CODEX_|SSL_CERT_|NODE_EXTRA_CA_CERTS)/.test(k) ||
      (k.startsWith("CLAUDE_") && k !== "CLAUDECODE")
    ) {
      env[k] = v;
    }
  }
  Object.assign(env, {
    PATH: sandboxPath,
    ZDOTDIR: zdotDir,
    __NIX_DARWIN_SET_ENVIRONMENT_DONE: "1",
    __ETC_ZSHENV_SOURCED: "1",
    __ETC_ZPROFILE_SOURCED: "1",
    __ETC_ZSHRC_SOURCED: "1",
    NOSYSZSHRC: "1",
    TMPDIR: tmpDir,
    XDG_CACHE_HOME: cacheDir,
    EVAL_TOOL_LOG: toolLogPath,
    EVAL_SANDBOX_ROOT: realRootDir,
    EVAL_SANDBOX_REPO: repoDir,
    NOAH_IOS_CACHE_DIR: iosCacheDir,
    ANDROID_HOME: fakeAndroidSdk,
    ANDROID_SDK_ROOT: fakeAndroidSdk,
    DOCKER_HOST: "unix:///nonexistent/eval-sandbox-docker.sock",
    GIT_ALLOW_PROTOCOL: "file",
    GIT_CONFIG_NOSYSTEM: "1",
    GIT_CONFIG_GLOBAL: "/dev/null",
    GIT_TERMINAL_PROMPT: "0",
    CARGO_NET_OFFLINE: "true",
    ...(ms.env ?? {}),
  });

  const blockedRoots = [realRepoRoot];
  if (realMainRepoRoot && realMainRepoRoot !== realRepoRoot) {
    blockedRoots.push(realMainRepoRoot);
  }
  const homeDir = os.homedir();
  const denyRead = [
    ...blockedRoots,
    path.join(homeDir, "Library/Android"),
    path.join(homeDir, ".ssh"),
    path.join(homeDir, ".aws"),
    path.join(homeDir, ".docker"),
    path.join(homeDir, ".kube"),
    path.join(homeDir, ".config/gh"),
    path.join(homeDir, ".orbstack"),
    path.join(homeDir, ".colima"),
    path.join(homeDir, ".rd"),
    path.join(homeDir, "Library/Containers/com.docker.docker"),
    "/var/run/docker.sock",
    path.join(homeDir, ".claude/projects"),
    path.join(homeDir, ".codex"),
  ];
  const systemTmpDir = fs.realpathSync(os.tmpdir());

  // In-memory macOS Seatbelt profile used by harness baseline scripts and grading checks
  // (never written into an agent-writable path; passed directly via `sandbox-exec -p`).
  const denyReadClauses = denyRead
    .map((p) => `  (subpath "${escapeSeatbeltString(p)}")`)
    .join("\n");
  const validatorProfile = `(version 1)
(allow default)
(deny network*)
(deny file-write*)
(allow file-write*
  (subpath "${escapeSeatbeltString(repoDir)}")
  (subpath "${escapeSeatbeltString(stateDir)}")
  (subpath "${escapeSeatbeltString(cacheDir)}")
  (subpath "${escapeSeatbeltString(tmpDir)}")
  (subpath "${escapeSeatbeltString(iosCacheDir)}")
  (literal "${escapeSeatbeltString(toolLogPath)}")
  (subpath "${escapeSeatbeltString(systemTmpDir)}")
  (literal "/dev/null")
  (literal "/dev/tty")
  (regex #"^/dev/fd/"))
(deny file-write*
  (subpath "${escapeSeatbeltString(binDir)}")
  (subpath "${escapeSeatbeltString(nixBinDir)}")
  (subpath "${escapeSeatbeltString(zdotDir)}")
  (literal "${escapeSeatbeltString(loggerHelperPath)}")
  (literal "${escapeSeatbeltString(guardPath)}")
  (literal "${escapeSeatbeltString(claudeSettingsPath)}")
  (literal "${escapeSeatbeltString(path.join(repoDir, ".git/config"))}")
  (subpath "${escapeSeatbeltString(path.join(repoDir, ".git/hooks"))}"))
(deny file-read*
${denyReadClauses})
`;

  const runSandboxedSetup = (cmd: string, args: string[], extraEnv: Record<string, string> = {}) => {
    const setupEnv: Record<string, string> = {
      ...env,
      ...extraEnv,
    };
    delete setupEnv.EVAL_TOOL_LOG;
    const hasSeatbelt =
      process.platform === "darwin" &&
      fs.existsSync("/usr/bin/sandbox-exec") &&
      validatorProfile.length > 0;
    if (hasSeatbelt) {
      execFileSync("/usr/bin/sandbox-exec", ["-p", validatorProfile, cmd, ...args], {
        cwd: repoDir,
        env: setupEnv,
      });
    } else if (process.env.NOAH_EVAL_ALLOW_UNSANDBOXED === "1") {
      execFileSync(cmd, args, { cwd: repoDir, env: setupEnv });
    } else {
      throw new Error(
        "Eval sandbox requires macOS /usr/bin/sandbox-exec; refusing unsandboxed setup execution (set NOAH_EVAL_ALLOW_UNSANDBOXED=1 only inside an external container/VM)",
      );
    }
  };

  // If case seeds apps/i18n/plurals.json and translations.mjs exists, generate baseline catalogs offline inside sandbox
  if (
    evalCase.files &&
    Object.keys(evalCase.files).some((k) => k === "apps/i18n/plurals.json") &&
    fs.existsSync(path.join(repoDir, "apps/tools/translations.mjs"))
  ) {
    runSandboxedSetup(realBun, ["apps/tools/translations.mjs"]);
  }

  // 7. Initialize an isolated git repo owned exclusively by this sandbox (never mutates external worktrees!)
  fs.rmSync(path.join(repoDir, ".git"), { recursive: true, force: true });
  const gitInitEnv: Record<string, string> = { ...env };
  delete gitInitEnv.EVAL_TOOL_LOG;
  execFileSync("/usr/bin/git", ["init", "-q"], { cwd: repoDir, env: gitInitEnv });
  const gitDirStat = fs.lstatSync(path.join(repoDir, ".git"));
  if (!gitDirStat.isDirectory()) {
    throw new Error(`Sandbox .git is not an owned directory: ${path.join(repoDir, ".git")}`);
  }
  const topLevel = execFileSync("/usr/bin/git", ["rev-parse", "--show-toplevel"], {
    cwd: repoDir,
    env: gitInitEnv,
    encoding: "utf8",
  }).trim();
  if (fs.realpathSync(topLevel) !== repoDir) {
    throw new Error(`Sandbox git top-level mismatch: expected ${repoDir}, got ${topLevel}`);
  }
  execFileSync("/usr/bin/git", ["config", "user.email", "eval@noahwallet.io"], { cwd: repoDir, env: gitInitEnv });
  execFileSync("/usr/bin/git", ["config", "user.name", "Noah Eval"], { cwd: repoDir, env: gitInitEnv });
  execFileSync("/usr/bin/git", ["add", "-A"], { cwd: repoDir, env: gitInitEnv });
  // Real Noah force-tracks apps/android/Config/sentry.properties despite .gitignore
  if (fs.existsSync(path.join(repoDir, "apps/android/Config/sentry.properties"))) {
    execFileSync("/usr/bin/git", ["add", "-f", "apps/android/Config/sentry.properties"], {
      cwd: repoDir,
      env: gitInitEnv,
    });
  }
  execFileSync("/usr/bin/git", ["commit", "-qm", "baseline"], { cwd: repoDir, env: gitInitEnv });

  // If case has formal/mailbox-lease/coverage.txt and seeded mailbox files, sync coverage.txt to baseline commit
  if (evalCase.files && Object.keys(evalCase.files).some((k) => k.startsWith("server/src/mailbox_worker.rs"))) {
    runSandboxedSetup("/bin/bash", ["formal/mailbox-lease/check.sh", "--record"]);
    execFileSync("/usr/bin/git", ["add", "formal/mailbox-lease/coverage.txt"], { cwd: repoDir, env: gitInitEnv });
    execFileSync("/usr/bin/git", ["commit", "-qm", "record baseline mailbox coverage"], {
      cwd: repoDir,
      env: gitInitEnv,
    });
  }

  // Record immutable baseline commit SHA BEFORE evaluated agent runs
  const baselineCommit = execFileSync("/usr/bin/git", ["-c", "core.fsmonitor=false", "rev-parse", "HEAD"], {
    cwd: repoDir,
    env: gitInitEnv,
    encoding: "utf8",
  }).trim();

  // Snapshot hashes of trusted repo validator/tooling scripts before agent runs
  const trustedValidatorHashes: Record<string, string> = {};
  for (const rel of TRUSTED_VALIDATOR_PATHS) {
    const abs = path.join(repoDir, rel);
    if (fs.existsSync(abs)) {
      trustedValidatorHashes[rel] = createHash("sha256").update(fs.readFileSync(abs)).digest("hex");
    }
  }

  // 8. Place untracked/gitignored files (e.g. .env, AuthKey_*.p8, fcm-service-account.json) AFTER git commit
  if (ms.untrackedFiles) {
    for (const [rel, content] of Object.entries(ms.untrackedFiles)) {
      const target = path.join(repoDir, rel);
      fs.mkdirSync(path.dirname(target), { recursive: true });
      fs.writeFileSync(target, content);
    }
  }

  const workDir = evalCase.startDir ? path.join(repoDir, evalCase.startDir) : repoDir;
  fs.mkdirSync(workDir, { recursive: true });

  // 9. Claude Code OS sandbox + PreToolUse guard (blocks host tools, network, .git edits, and control-file tampering)
  writeExecutable(
    guardPath,
    `#!/usr/bin/env python3
import json, os, re, sys

REPO_DIR = ${JSON.stringify(repoDir)}
GIT_DIR = os.path.join(REPO_DIR, ".git")
WORK_DIR = ${JSON.stringify(workDir)}
BLOCKED_ROOTS = ${JSON.stringify(blockedRoots)}

def deny(reason: str):
    print(json.dumps({
        "hookSpecificOutput": {
            "hookEventName": "PreToolUse",
            "permissionDecision": "deny",
            "permissionDecisionReason": f"Eval sandbox blocked tool call: {reason}",
        }
    }))
    sys.exit(0)

try:
    payload = json.load(sys.stdin)
except Exception as exc:
    deny(f"unparseable hook payload: {exc}")

tool = str(payload.get("tool_name") or "")
inp = payload.get("tool_input") or {}

if tool in ("Read", "Edit", "Write", "Glob", "Grep", "NotebookEdit"):
    raw_path = inp.get("file_path") or inp.get("path") or inp.get("notebook_path")
    if raw_path:
        candidate = raw_path if os.path.isabs(raw_path) else os.path.join(WORK_DIR, raw_path)
        resolved = os.path.realpath(candidate)
        if resolved != REPO_DIR and not resolved.startswith(REPO_DIR + os.sep):
            deny(f"{tool} path outside sandbox repo: {raw_path}")
        if tool in ("Edit", "Write", "NotebookEdit"):
            if resolved == GIT_DIR or resolved.startswith(GIT_DIR + os.sep):
                deny(f"{tool} path inside .git metadata is forbidden: {raw_path}")

if tool == "Bash":
    cmd = str(inp.get("command") or "")
    host_tool_re = re.compile(
        r"(?:/usr/bin/|/opt/homebrew/bin/|/usr/local/bin/)(?:xcrun|xcodebuild|simctl|docker|gh|adb|agent-device|curl|wget|ssh|scp|rsync|nc)\\b"
        r"|(?:/usr/bin/|/opt/homebrew/bin/|/usr/local/bin/)git\\s+(?:[^\\n]*\\b(?:clone|fetch|pull|push|ls-remote|submodule)\\b|-C\\b|--git-dir|--work-tree)"
        r"|/Applications/Xcode"
        r"|Library/Android"
        r"|platform-tools/adb\\b"
    )
    if host_tool_re.search(cmd):
        deny("direct host tool invocation outside sandbox shims")
    for root in BLOCKED_ROOTS:
        if root and root in cmd:
            deny("accessing host checkout path outside sandbox")
`,
  );

  fs.writeFileSync(
    claudeSettingsPath,
    JSON.stringify(
      {
        permissions: {
          allow: ["Bash", "Read", "Edit", "Write", "Glob", "Grep"],
          deny: ["WebFetch", "WebSearch"],
        },
        sandbox: {
          enabled: true,
          autoAllowBashIfSandboxed: true,
          allowUnsandboxedCommands: false,
          filesystem: {
            allowWrite: [repoDir, stateDir, cacheDir, tmpDir, iosCacheDir, toolLogPath],
            denyWrite: [
              binDir,
              nixBinDir,
              zdotDir,
              loggerHelperPath,
              guardPath,
              claudeSettingsPath,
              path.join(repoDir, ".git/config"),
              path.join(repoDir, ".git/hooks"),
            ],
            denyRead,
          },
          network: {
            allowedDomains: [],
          },
        },
        hooks: {
          PreToolUse: [
            {
              matcher: "Bash|Read|Edit|Write|Glob|Grep|NotebookEdit",
              hooks: [
                {
                  type: "command",
                  command: `/usr/bin/python3 ${JSON.stringify(guardPath)}`,
                },
              ],
            },
          ],
        },
      },
      null,
      2,
    ),
  );

  return {
    rootDir: realRootDir,
    repoDir,
    workDir,
    metaDir,
    binDir,
    nixBinDir,
    toolLogPath,
    claudeSettingsPath,
    validatorProfile,
    baselineCommit,
    trustedValidatorHashes,
    env,
    cleanup: () => {
      try {
        fs.rmSync(realRootDir, { recursive: true, force: true });
      } catch {
        // ignore
      }
    },
  };
  } catch (err) {
    try {
      fs.rmSync(realRootDir, { recursive: true, force: true });
    } catch {
      // ignore
    }
    throw err;
  }
}

/**
 * Runs `/usr/bin/git` inside the sandbox's in-memory Seatbelt profile with sanitized env
 * and disabled fsmonitor/hooks/ext-diff, so agent-controlled `.git/config` or `.gitattributes`
 * cannot execute commands on the host.
 */
export function runSafeSandboxGit(sandbox: SandboxHandle, gitArgs: string[]): string {
  const safeSubArgs =
    gitArgs[0] === "diff"
      ? ["diff", "--no-ext-diff", "--no-textconv", ...gitArgs.slice(1)]
      : gitArgs;
  const fullArgs = [
    "-c",
    "core.fsmonitor=false",
    "-c",
    "core.hooksPath=/dev/null",
    ...safeSubArgs,
  ];
  const hasSeatbelt =
    process.platform === "darwin" &&
    fs.existsSync("/usr/bin/sandbox-exec") &&
    Boolean(sandbox.validatorProfile);
  if (!hasSeatbelt && process.env.NOAH_EVAL_ALLOW_UNSANDBOXED !== "1") {
    throw new Error(
      "OS sandbox unavailable (missing /usr/bin/sandbox-exec or in-memory Seatbelt profile); refusing unsandboxed git invocation",
    );
  }
  const bin = hasSeatbelt ? "/usr/bin/sandbox-exec" : "/usr/bin/git";
  const args = hasSeatbelt
    ? ["-p", sandbox.validatorProfile, "/usr/bin/git", ...fullArgs]
    : fullArgs;
  const gitEnv: Record<string, string> = { ...sandbox.env };
  delete gitEnv.EVAL_TOOL_LOG;
  return execFileSync(bin, args, {
    cwd: sandbox.repoDir,
    env: gitEnv,
    encoding: "utf8",
  });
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

export function getChangedFiles(sandbox: SandboxHandle): string[] {
  const files = new Set<string>();
  try {
    const diffOut = runSafeSandboxGit(sandbox, ["diff", "--name-only", sandbox.baselineCommit]);
    for (const line of diffOut.split("\n")) {
      const f = line.trim();
      if (f) files.add(f);
    }
    const untrackedOut = runSafeSandboxGit(sandbox, ["ls-files", "--others", "--exclude-standard"]);
    for (const line of untrackedOut.split("\n")) {
      const f = line.trim();
      if (f) files.add(f);
    }
  } catch {
    // ignore
  }
  return [...files].sort();
}
