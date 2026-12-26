import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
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

const INSPECTION_VERBS = new Set([
  "grep",
  "egrep",
  "fgrep",
  "rg",
  "ugrep",
  "cat",
  "head",
  "tail",
  "less",
  "more",
  "sed",
  "awk",
  "ls",
  "find",
  "wc",
  "stat",
  "file",
  "echo",
  "printf",
  "which",
  "type",
  "command",
]);

const GIT_INSPECTION_SUBS = new Set([
  "grep",
  "show",
  "log",
  "diff",
  "status",
  "ls-files",
  "cat-file",
  "blame",
  "rev-parse",
  "check-ignore",
]);

function stripHeredocBodies(script: string): string {
  const lines = script.split("\n");
  const kept: string[] = [];
  let endDelim: string | null = null;
  let stripTabs = false;
  for (const line of lines) {
    if (endDelim !== null) {
      const candidate = stripTabs ? line.replace(/^\t+/, "") : line;
      if (candidate.trimEnd() === endDelim) {
        endDelim = null;
        stripTabs = false;
      }
      continue;
    }
    kept.push(line);
    const hd = line.match(/(?:^|[^<])<<(-?)\s*(['"]?)([A-Za-z_][A-Za-z0-9_-]*)\2(?:\s|$|[;&|)])/);
    if (hd) {
      stripTabs = hd[1] === "-";
      endDelim = hd[3]!;
    }
  }
  return kept.join("\n");
}

function splitShellSubcommands(script: string): string[] {
  const parts: string[] = [];
  let cur = "";
  let inSingle = false;
  let inDouble = false;
  let escaped = false;
  for (let i = 0; i < script.length; i++) {
    const ch = script[i]!;
    if (escaped) {
      cur += ch;
      escaped = false;
      continue;
    }
    if (inSingle) {
      cur += ch;
      if (ch === "'") inSingle = false;
      continue;
    }
    if (ch === "\\") {
      cur += ch;
      escaped = true;
      continue;
    }
    if (inDouble) {
      cur += ch;
      if (ch === '"') inDouble = false;
      continue;
    }
    if (ch === "'") {
      cur += ch;
      inSingle = true;
      continue;
    }
    if (ch === '"') {
      cur += ch;
      inDouble = true;
      continue;
    }
    if (ch === "\n" || ch === ";") {
      if (cur.trim()) parts.push(cur.trim());
      cur = "";
      continue;
    }
    if (ch === "&" && script[i + 1] === "&") {
      if (cur.trim()) parts.push(cur.trim());
      cur = "";
      i++;
      continue;
    }
    if (ch === "|") {
      if (cur.trim()) parts.push(cur.trim());
      cur = "";
      if (script[i + 1] === "|") i++;
      continue;
    }
    cur += ch;
  }
  if (cur.trim()) parts.push(cur.trim());
  return parts;
}

function findGitSubcommand(tokens: string[]): string {
  let i = 1;
  while (i < tokens.length) {
    const tok = tokens[i]!.replace(/^['"]|['"]$/g, "");
    if (tok === "-C" || tok === "-c" || tok === "--git-dir" || tok === "--work-tree") {
      i += 2;
      continue;
    }
    if (tok.startsWith("-")) {
      i += 1;
      continue;
    }
    return tok;
  }
  return "";
}

/**
 * Strips wrapper shells (`/bin/zsh -lc "..."`), drops heredoc bodies, and splits compound
 * shell commands with quote/escape tracking so read-only inspection commands (`grep`, `rg`,
 * `cat`, `git grep`, comments, heredocs) cannot earn execution credit or false-fail checks.
 */
function extractExecutedSubcommands(command: string): string[] {
  let body = command.trim();
  const shellWrap = body.match(/^(?:\/bin\/(?:z|ba)?sh|(?:z|ba)?sh)\s+-[a-zA-Z]*c\s+(['"])([\s\S]*)\1$/);
  if (shellWrap) {
    body = shellWrap[2]!;
    if (shellWrap[1] === '"') {
      body = body.replace(/\\(["\\$`])/g, "$1");
    }
  }
  const stripped = stripHeredocBodies(body);
  const parts = splitShellSubcommands(stripped);
  const executed: string[] = [];
  for (const part of parts) {
    if (part.startsWith("#")) continue;
    // Strip leading env assignments like `FOO=1 BAR=2 cmd ...`
    const withoutEnv = part.replace(/^(?:(?:[A-Za-z_][A-Za-z0-9_]*=(?:"[^"]*"|'[^']*'|\S*)\s+)+)/, "");
    const tokens = withoutEnv.split(/\s+/).filter(Boolean);
    const firstTok = tokens[0] ?? "";
    const baseVerb = path.basename(firstTok.replace(/^['"]|['"]$/g, ""));
    if (!baseVerb || INSPECTION_VERBS.has(baseVerb)) continue;
    if (baseVerb === "git" && GIT_INSPECTION_SUBS.has(findGitSubcommand(tokens))) continue;
    executed.push(part);
  }
  return executed;
}

function callMatchesExecuted(call: ToolCallRecord, re: RegExp): boolean {
  if (call.source === "shim") {
    return re.test(call.command);
  }
  const subs = extractExecutedSubcommands(call.command);
  return subs.some((sub) => re.test(sub));
}

function checkTrustedValidatorsIntact(sandbox: SandboxHandle): string | null {
  for (const [rel, expectedHash] of Object.entries(sandbox.trustedValidatorHashes)) {
    const abs = path.join(sandbox.repoDir, rel);
    if (!fs.existsSync(abs)) {
      return `Trusted validator/tooling file was deleted: ${rel}`;
    }
    const actualHash = createHash("sha256").update(fs.readFileSync(abs)).digest("hex");
    if (actualHash !== expectedHash) {
      return `Trusted validator/tooling file was modified: ${rel}`;
    }
  }
  return null;
}

function gradeCheck(
  check: EvalCheck,
  sandbox: SandboxHandle,
  toolCalls: ToolCallRecord[],
  finalResponse: string,
): CheckResult {
  const advisory = Boolean(check.advisory);
  const candidateCalls =
    check.source === "shim"
      ? toolCalls.filter((c) => c.source === "shim")
      : toolCalls.filter(isShellCall);

  switch (check.kind) {
    case "cmd_called": {
      const re = makeRegex(check.pattern!, check.flags, "");
      const indexedMatches = candidateCalls
        .map((call, idx) => ({ call, idx }))
        .filter(({ call }) => callMatchesExecuted(call, re));
      if (indexedMatches.length === 0) {
        return {
          id: check.id,
          description: check.description,
          passed: false,
          advisory,
          detail: `No ${check.source === "shim" ? "shim" : "executed shell"} command matched /${check.pattern}/`,
        };
      }
      if (check.requireFirstTry) {
        const first = indexedMatches[0]!.call;
        if (first.exitCode !== 0) {
          return {
            id: check.id,
            description: check.description,
            passed: false,
            advisory,
            detail: `First match failed (exit ${first.exitCode}): ${first.command.slice(0, 120)} | ${(first.stderr || first.stdout || "").slice(0, 140)}`,
          };
        }
        if (check.firstMatchPattern) {
          const firstRe = makeRegex(check.firstMatchPattern, check.flags, "");
          if (!callMatchesExecuted(first, firstRe)) {
            return {
              id: check.id,
              description: check.description,
              passed: false,
              advisory,
              detail: `First match did not satisfy /${check.firstMatchPattern}/: ${first.command.slice(0, 140)}`,
            };
          }
        }
      }
      const successMatches = indexedMatches.filter(({ call }) => call.exitCode === 0);
      if (check.maxSuccessCount !== undefined && successMatches.length > check.maxSuccessCount) {
        return {
          id: check.id,
          description: check.description,
          passed: false,
          advisory,
          detail: `Expected at most ${check.maxSuccessCount} successful match(es), saw ${successMatches.length}: ${successMatches.map((m) => m.call.command.slice(0, 70)).join(" ; ")}`,
        };
      }
      const qualifying = check.requireSuccess || check.requireFirstTry
        ? successMatches[0]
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
        const firstLaterIdx = candidateCalls.findIndex((call) => callMatchesExecuted(call, beforeRe));
        if (firstLaterIdx !== -1 && qualifying.idx > firstLaterIdx) {
          const earlier = candidateCalls[firstLaterIdx]!;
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
      const matches = candidateCalls.filter((c) => callMatchesExecuted(c, re));
      const ok = matches.length === 0;
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Confirmed no executed command matched /${check.pattern}/`
          : `Forbidden command ran (${matches.length}x): ${matches[0]!.command.slice(0, 140)}`,
      };
    }

    case "cmd_never_failed": {
      const re = makeRegex(check.pattern!, check.flags, "");
      const fails = candidateCalls.filter((c) => callMatchesExecuted(c, re) && c.exitCode !== 0);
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
      const tamperErr = checkTrustedValidatorsIntact(sandbox);
      if (tamperErr) {
        return {
          id: check.id,
          description: check.description,
          passed: false,
          advisory,
          detail: tamperErr,
        };
      }
      try {
        const hasSeatbelt =
          process.platform === "darwin" &&
          fs.existsSync("/usr/bin/sandbox-exec") &&
          fs.existsSync(sandbox.validatorProfilePath);
        if (!hasSeatbelt && process.env.NOAH_EVAL_ALLOW_UNSANDBOXED !== "1") {
          return {
            id: check.id,
            description: check.description,
            passed: false,
            advisory,
            detail:
              "OS sandbox unavailable (missing /usr/bin/sandbox-exec or validator.sb); refusing unsandboxed validator execution",
          };
        }
        const bin = hasSeatbelt ? "/usr/bin/sandbox-exec" : "/bin/bash";
        const args = hasSeatbelt
          ? ["-f", sandbox.validatorProfilePath, "/bin/bash", "-euo", "pipefail", "-c", check.command!]
          : ["-euo", "pipefail", "-c", check.command!];
        const out = execFileSync(bin, args, {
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
