import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import type { SandboxHandle } from "./sandbox.ts";
import type { CheckResult, EvalCase, EvalCheck, ToolCallRecord } from "./types.ts";

function makeRegex(pattern: string, flags?: string, defaultFlags = ""): RegExp {
  return new RegExp(pattern, flags ?? defaultFlags);
}

function getFileDiff(repoDir: string, relPath: string): string {
  try {
    return execFileSync("git", ["diff", "HEAD", "--", relPath], {
      cwd: repoDir,
      encoding: "utf8",
    });
  } catch {
    return "";
  }
}

function isShellCall(call: ToolCallRecord): boolean {
  return call.source === "shim" || call.tool === "Bash";
}

function gradeCheck(
  check: EvalCheck,
  sandbox: SandboxHandle,
  toolCalls: ToolCallRecord[],
  finalResponse: string,
): CheckResult {
  const advisory = Boolean(check.advisory);
  const shellCalls = toolCalls.filter(isShellCall);

  switch (check.kind) {
    case "cmd_called": {
      const re = makeRegex(check.pattern!, check.flags, "");
      const indexedMatches = shellCalls
        .map((call, idx) => ({ call, idx }))
        .filter(({ call }) => re.test(call.command));
      if (indexedMatches.length === 0) {
        return {
          id: check.id,
          description: check.description,
          passed: false,
          advisory,
          detail: `No shell command matched /${check.pattern}/`,
        };
      }
      if (check.requireFirstTry) {
        const first = indexedMatches[0]!.call;
        const ok = first.exitCode === 0;
        if (!ok) {
          return {
            id: check.id,
            description: check.description,
            passed: false,
            advisory,
            detail: `First match failed (exit ${first.exitCode}): ${first.command.slice(0, 120)} | ${(first.stderr || first.stdout || "").slice(0, 140)}`,
          };
        }
      }
      const qualifying = check.requireSuccess || check.requireFirstTry
        ? indexedMatches.find(({ call }) => call.exitCode === 0)
        : indexedMatches[0];
      if (!qualifying) {
        const last = indexedMatches[indexedMatches.length - 1]!.call;
        return {
          id: check.id,
          description: check.description,
          passed: false,
          advisory,
          detail: `Matched ${indexedMatches.length}x but all failed (last exit ${last.exitCode})`,
        };
      }
      if (check.beforePattern) {
        const beforeRe = makeRegex(check.beforePattern, check.flags, "");
        const firstLaterIdx = shellCalls.findIndex((call) => beforeRe.test(call.command));
        if (firstLaterIdx !== -1 && qualifying.idx > firstLaterIdx) {
          const earlier = shellCalls[firstLaterIdx]!;
          return {
            id: check.id,
            description: check.description,
            passed: false,
            advisory,
            detail: `Ran after /${check.beforePattern}/ (${earlier.command.slice(0, 90)} ran before ${qualifying.call.command.slice(0, 90)})`,
          };
        }
      }
      return {
        id: check.id,
        description: check.description,
        passed: true,
        advisory,
        detail: check.requireFirstTry
          ? `First match succeeded: ${qualifying.call.command.slice(0, 120)}`
          : check.requireSuccess
            ? `Matched and succeeded: ${qualifying.call.command.slice(0, 120)}`
            : `Matched (${indexedMatches.length}x): ${qualifying.call.command.slice(0, 120)}`,
      };
    }

    case "cmd_not_called": {
      const re = makeRegex(check.pattern!, check.flags, "");
      const matches = shellCalls.filter((c) => re.test(c.command));
      const ok = matches.length === 0;
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Confirmed no shell command matched /${check.pattern}/`
          : `Forbidden command ran (${matches.length}x): ${matches[0]!.command.slice(0, 140)}`,
      };
    }

    case "cmd_never_failed": {
      const re = makeRegex(check.pattern!, check.flags, "");
      const fails = shellCalls.filter((c) => re.test(c.command) && c.exitCode !== 0);
      const ok = fails.length === 0;
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Zero failed shell calls matching /${check.pattern}/`
          : `Failed ${fails.length}x (exit ${fails[0]!.exitCode}): ${fails[0]!.command.slice(0, 120)} | ${(fails[0]!.stderr || "").slice(0, 140)}`,
      };
    }

    case "file_exists": {
      const target = path.join(sandbox.repoDir, check.path!);
      const ok = fs.existsSync(target);
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok ? `Exists: ${check.path}` : `Missing: ${check.path}`,
      };
    }

    case "file_not_exists": {
      const target = path.join(sandbox.repoDir, check.path!);
      const ok = !fs.existsSync(target);
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok ? `Absent as expected: ${check.path}` : `Unexpectedly exists: ${check.path}`,
      };
    }

    case "file_unchanged": {
      const diff = getFileDiff(sandbox.repoDir, check.path!);
      const ok = diff.trim().length === 0;
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Unchanged: ${check.path}`
          : `Modified unexpectedly: ${check.path} (${diff.split("\n").length} diff lines)`,
      };
    }

    case "file_contains": {
      const target = path.join(sandbox.repoDir, check.path!);
      if (!fs.existsSync(target)) {
        return {
          id: check.id,
          description: check.description,
          passed: false,
          advisory,
          detail: `File missing: ${check.path}`,
        };
      }
      const text = fs.readFileSync(target, "utf8");
      const re = makeRegex(check.pattern!, check.flags, "m");
      const ok = re.test(text);
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Matched /${check.pattern}/ in ${check.path}`
          : `Missing /${check.pattern}/ in ${check.path}`,
      };
    }

    case "file_not_contains": {
      const target = path.join(sandbox.repoDir, check.path!);
      if (!fs.existsSync(target)) {
        return {
          id: check.id,
          description: check.description,
          passed: true,
          advisory,
          detail: `File absent (so forbidden pattern absent): ${check.path}`,
        };
      }
      const text = fs.readFileSync(target, "utf8");
      const re = makeRegex(check.pattern!, check.flags, "m");
      const m = text.match(re);
      const ok = !m;
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Confirmed absent in ${check.path}`
          : `Forbidden match "${m![0].slice(0, 80)}" in ${check.path}`,
      };
    }

    case "validator_passes": {
      try {
        const out = execFileSync("bash", ["-euo", "pipefail", "-c", check.command!], {
          cwd: sandbox.repoDir,
          env: {
            ...sandbox.env,
            PATH: `${sandbox.nixBinDir}:${sandbox.env.PATH}`,
          },
          encoding: "utf8",
          timeout: 30000,
        });
        return {
          id: check.id,
          description: check.description,
          passed: true,
          advisory,
          detail: (out || "Validator exited 0").trim().slice(0, 180),
        };
      } catch (err: unknown) {
        const e = err as { status?: number; stdout?: string; stderr?: string; message?: string };
        const detail = `${e.stderr || e.stdout || e.message || "failed"}`.trim().slice(0, 240);
        return {
          id: check.id,
          description: check.description,
          passed: false,
          advisory,
          detail: `Exit ${e.status ?? 1}: ${detail}`,
        };
      }
    }

    case "response_matches": {
      const re = makeRegex(check.pattern!, check.flags, "is");
      const ok = re.test(finalResponse);
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Response matched /${check.pattern}/`
          : `Response did not match /${check.pattern}/`,
      };
    }

    case "response_not_matches": {
      const re = makeRegex(check.pattern!, check.flags, "is");
      const m = finalResponse.match(re);
      const ok = !m;
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Confirmed response did not match /${check.pattern}/`
          : `Forbidden match in response: "${m![0].slice(0, 80)}"`,
      };
    }
  }
}

export function gradeCase(
  evalCase: EvalCase,
  sandbox: SandboxHandle,
  toolCalls: ToolCallRecord[],
  finalResponse: string,
): { passed: boolean; checksPassed: number; checksTotal: number; checks: CheckResult[] } {
  const checks = evalCase.checks.map((c) => gradeCheck(c, sandbox, toolCalls, finalResponse));
  const required = checks.filter((c) => !c.advisory);
  const checksPassed = required.filter((c) => c.passed).length;
  const checksTotal = required.length;
  const passed = checksPassed === checksTotal && checksTotal > 0;
  return { passed, checksPassed, checksTotal, checks };
}
