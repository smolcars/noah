import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { runSafeSandboxGit, type SandboxHandle } from "./sandbox.ts";
import type { CheckResult, EvalCase, EvalCheck, ToolCallRecord } from "./types.ts";

function makeRegex(pattern: string, flags?: string, defaultFlags = ""): RegExp {
  return new RegExp(pattern, flags ?? defaultFlags);
}

function getFileDiff(sandbox: SandboxHandle, relPath: string): { ok: true; diff: string } | { ok: false; error: string } {
  try {
    const diff = runSafeSandboxGit(sandbox, ["diff", sandbox.baselineCommit, "--", relPath]);
    return { ok: true, diff };
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : String(err);
    return { ok: false, error: msg.slice(0, 200) };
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

/**
 * Decodes a single POSIX shell-quoted word (including shlex-style concatenated `'...'` and `"..."`
 * segments emitted by Codex `/bin/zsh -lc ...`). Returns null if unquoted whitespace or an
 * unclosed quote is encountered.
 */
function unquotePosixShellWord(word: string): string | null {
  let out = "";
  let i = 0;
  while (i < word.length) {
    const ch = word[i]!;
    if (ch === "'") {
      i++;
      const end = word.indexOf("'", i);
      if (end === -1) return null;
      out += word.slice(i, end);
      i = end + 1;
      continue;
    }
    if (ch === '"') {
      i++;
      let closed = false;
      while (i < word.length) {
        const c = word[i]!;
        if (c === "\\") {
          if (i + 1 >= word.length) return null;
          const next = word[i + 1]!;
          if (next === '"' || next === "\\" || next === "$" || next === "`") {
            out += next;
          } else if (next === "\n") {
            // line continuation inside double quotes
          } else {
            out += "\\" + next;
          }
          i += 2;
          continue;
        }
        if (c === '"') {
          i++;
          closed = true;
          break;
        }
        out += c;
        i++;
      }
      if (!closed) return null;
      continue;
    }
    if (ch === "\\") {
      if (i + 1 >= word.length) return null;
      if (word[i + 1] !== "\n") out += word[i + 1]!;
      i += 2;
      continue;
    }
    if (ch === " " || ch === "\t" || ch === "\n" || ch === "\r") {
      return null;
    }
    out += ch;
    i++;
  }
  return out;
}

/**
 * Single-pass quote-, comment-, and heredoc-aware shell subcommand splitter:
 * - Splits only on unquoted `\n`, `;`, `&&`, `||`, `|`.
 * - Ignores `# ...` comments to end-of-line (so `;` or commands inside comments are ignored).
 * - Recognizes `<<` / `<<-` heredoc operators only when unquoted, skipping their bodies after `\n`.
 */
function splitShellSubcommands(script: string): string[] {
  const parts: string[] = [];
  const pendingHeredocs: Array<{ delim: string; stripTabs: boolean }> = [];
  let cur = "";
  let inSingle = false;
  let inDouble = false;
  let escaped = false;

  let i = 0;
  while (i < script.length) {
    const ch = script[i]!;
    if (escaped) {
      cur += ch;
      escaped = false;
      i++;
      continue;
    }
    if (inSingle) {
      cur += ch;
      if (ch === "'") inSingle = false;
      i++;
      continue;
    }
    if (ch === "\\") {
      cur += ch;
      escaped = true;
      i++;
      continue;
    }
    if (inDouble) {
      cur += ch;
      if (ch === '"') inDouble = false;
      i++;
      continue;
    }
    if (ch === "'") {
      cur += ch;
      inSingle = true;
      i++;
      continue;
    }
    if (ch === '"') {
      cur += ch;
      inDouble = true;
      i++;
      continue;
    }
    // Unquoted `#` starts a shell comment only at start of command or after whitespace
    if (ch === "#" && (cur.length === 0 || /\s$/.test(cur))) {
      while (i < script.length && script[i] !== "\n") i++;
      continue;
    }
    // Unquoted here-string `<<<`: consume all three `<` so trailing `<<` isn't misparsed as a heredoc
    if (ch === "<" && script[i + 1] === "<" && script[i + 2] === "<") {
      cur += "<<<";
      i += 3;
      continue;
    }
    // Unquoted heredoc operator `<<` / `<<-` (not `<<<` here-string)
    if (ch === "<" && script[i + 1] === "<" && script[i + 2] !== "<" && script[i - 1] !== "<") {
      const rest = script.slice(i);
      const hd = rest.match(/^<<(-?)\s*(?:(['"])([A-Za-z_][A-Za-z0-9_-]*)\2|\\?([A-Za-z_][A-Za-z0-9_-]*))(?:\s|$|[;&|)])/);
      if (hd) {
        pendingHeredocs.push({ delim: (hd[3] ?? hd[4])!, stripTabs: hd[1] === "-" });
        const matchedLen = hd[0].length - (/[;&|)\s]$/.test(hd[0]) ? 1 : 0);
        cur += rest.slice(0, matchedLen);
        i += matchedLen;
        continue;
      }
    }
    if (ch === "\n") {
      if (cur.trim()) parts.push(cur.trim());
      cur = "";
      i++;
      // Consume queued heredoc bodies on subsequent lines
      while (pendingHeredocs.length > 0 && i < script.length) {
        const hd = pendingHeredocs.shift()!;
        while (i < script.length) {
          const nl = script.indexOf("\n", i);
          const lineEnd = nl === -1 ? script.length : nl;
          const rawLine = script.slice(i, lineEnd);
          i = nl === -1 ? script.length : nl + 1;
          const candidate = hd.stripTabs ? rawLine.replace(/^\t+/, "") : rawLine;
          if (candidate.trimEnd() === hd.delim) break;
        }
      }
      continue;
    }
    if (ch === ";") {
      if (cur.trim()) parts.push(cur.trim());
      cur = "";
      i++;
      continue;
    }
    if (ch === "&" && script[i + 1] === "&") {
      if (cur.trim()) parts.push(cur.trim());
      cur = "";
      i += 2;
      continue;
    }
    if (ch === "|") {
      if (cur.trim()) parts.push(cur.trim());
      cur = "";
      i += script[i + 1] === "|" ? 2 : 1;
      continue;
    }
    cur += ch;
    i++;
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
 * Strips wrapper shells (`/bin/zsh -lc ...`, including Codex concatenated shlex quoting),
 * skips `#` comments and unquoted heredoc bodies, and splits compound shell commands with
 * quote/escape tracking so read-only inspection commands (`grep`, `rg`, `cat`, `git grep`)
 * cannot earn execution credit or false-fail checks.
 */
function extractExecutedSubcommands(command: string): string[] {
  let body = command.trim();
  const shellWrap = body.match(/^(?:\/bin\/(?:z|ba)?sh|(?:z|ba)?sh)\s+-[a-zA-Z]*c\s+([\s\S]+)$/);
  if (shellWrap) {
    const decoded = unquotePosixShellWord(shellWrap[1]!.trim());
    if (decoded !== null) {
      body = decoded;
    }
  }
  const parts = splitShellSubcommands(body);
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

interface GhaEvalContext {
  needs: Record<string, { result: string; outputs: Record<string, string> }>;
  scope: "job" | "step";
  priorStepFailed: boolean;
  env: Record<string, string>;
}

type GhaTok =
  | { kind: "str"; val: string }
  | { kind: "num"; val: number }
  | { kind: "ident"; val: string }
  | { kind: "op"; val: string };

function tokenizeGhaExpr(expr: string): GhaTok[] {
  const toks: GhaTok[] = [];
  let i = 0;
  while (i < expr.length) {
    const ch = expr[i]!;
    if (/\s/.test(ch)) {
      i++;
      continue;
    }
    if (ch === "'") {
      i++;
      let s = "";
      let closed = false;
      while (i < expr.length) {
        if (expr[i] === "'") {
          if (expr[i + 1] === "'") {
            s += "'";
            i += 2;
            continue;
          }
          i++;
          closed = true;
          break;
        }
        s += expr[i++];
      }
      if (!closed) {
        throw new Error(`Unclosed string literal in GHA expression: ${expr}`);
      }
      toks.push({ kind: "str", val: s });
      continue;
    }
    if (ch === '"') {
      throw new Error(`Double-quoted string literals are invalid in GHA expressions (use single quotes): ${expr}`);
    }
    const two = expr.slice(i, i + 2);
    if (two === "==" || two === "!=" || two === "&&" || two === "||") {
      toks.push({ kind: "op", val: two });
      i += 2;
      continue;
    }
    if ("!(),.[]*".includes(ch)) {
      toks.push({ kind: "op", val: ch });
      i++;
      continue;
    }
    const numMatch = expr.slice(i).match(/^\d+(?:\.\d+)?(?![A-Za-z_-])/);
    if (numMatch) {
      toks.push({ kind: "num", val: Number(numMatch[0]!) });
      i += numMatch[0]!.length;
      continue;
    }
    const m = expr.slice(i).match(/^[A-Za-z0-9_-]+/);
    if (!m) {
      throw new Error(`Unsupported token in GHA expression near: ${expr.slice(i, i + 20)}`);
    }
    toks.push({ kind: "ident", val: m[0]! });
    i += m[0]!.length;
  }
  return toks;
}

function ghaTruthy(v: unknown): boolean {
  if (v === null || v === undefined || v === false || v === 0 || v === "" || Number.isNaN(v)) {
    return false;
  }
  return true;
}

function toGhaNumber(v: unknown): number {
  if (v === null || v === undefined) return 0;
  if (typeof v === "boolean") return v ? 1 : 0;
  if (typeof v === "number") return v;
  if (typeof v === "string") {
    const t = v.trim();
    if (t === "") return 0;
    const n = Number(t);
    return Number.isFinite(n) ? n : Number.NaN;
  }
  return Number.NaN;
}

function ghaEqual(a: unknown, b: unknown): boolean {
  const na = a === undefined ? null : a;
  const nb = b === undefined ? null : b;
  if (na === null && nb === null) return true;
  if (typeof na === "string" && typeof nb === "string") {
    return na.toLowerCase() === nb.toLowerCase();
  }
  if (typeof na === "boolean" && typeof nb === "boolean") return na === nb;
  if (typeof na === "number" && typeof nb === "number") return na === nb;
  if (typeof na === "object" && na !== null && typeof nb === "object" && nb !== null) {
    return na === nb;
  }
  return toGhaNumber(na) === toGhaNumber(nb);
}

function ghaLookupProp(target: unknown, key: string): unknown {
  if (target === null || target === undefined) return null;
  if (Array.isArray(target)) {
    // GHA object filter projection: accessing `.prop` on an array from `*` projects over elements
    const projected: unknown[] = [];
    for (const item of target) {
      const v = ghaLookupProp(item, key);
      if (v !== null && v !== undefined) projected.push(v);
    }
    return projected;
  }
  if (typeof target !== "object") return null;
  const rec = target as Record<string, unknown>;
  if (Object.prototype.hasOwnProperty.call(rec, key)) return rec[key] ?? null;
  const low = key.toLowerCase();
  for (const [k, v] of Object.entries(rec)) {
    if (k.toLowerCase() === low) return v ?? null;
  }
  return null;
}

function ghaProjectWildcard(target: unknown): unknown[] {
  if (target === null || target === undefined) return [];
  if (Array.isArray(target)) {
    const out: unknown[] = [];
    for (const item of target) {
      if (Array.isArray(item)) out.push(...item);
      else if (item && typeof item === "object") out.push(...Object.values(item as Record<string, unknown>));
    }
    return out;
  }
  if (typeof target === "object") {
    return Object.values(target as Record<string, unknown>);
  }
  return [];
}

function evalGhaExpr(expr: string, ctx: GhaEvalContext): unknown {
  const toks = tokenizeGhaExpr(expr);
  let pos = 0;
  const peek = () => toks[pos];
  const next = () => toks[pos++];

  const rootContexts: Record<string, unknown> = {
    needs: ctx.needs,
    env: ctx.env,
    github: { event_name: "pull_request" },
  };

  function parseOr(): unknown {
    let left = parseAnd();
    while (peek()?.kind === "op" && peek()!.val === "||") {
      next();
      const right = parseAnd();
      left = ghaTruthy(left) ? left : right;
    }
    return left;
  }

  function parseAnd(): unknown {
    let left = parseEq();
    while (peek()?.kind === "op" && peek()!.val === "&&") {
      next();
      const right = parseEq();
      left = ghaTruthy(left) ? right : left;
    }
    return left;
  }

  function parseEq(): unknown {
    let left = parseUnary();
    while (peek()?.kind === "op" && (peek()!.val === "==" || peek()!.val === "!=")) {
      const op = next()!.val;
      const right = parseUnary();
      const eq = ghaEqual(left, right);
      left = op === "==" ? eq : !eq;
    }
    return left;
  }

  function parseUnary(): unknown {
    if (peek()?.kind === "op" && peek()!.val === "!") {
      next();
      return !ghaTruthy(parseUnary());
    }
    return parsePostfix();
  }

  function parsePostfix(): unknown {
    let val = parseAtom();
    while (true) {
      const tok = peek();
      if (tok?.kind === "op" && tok.val === ".") {
        next();
        const prop = next();
        if (prop?.kind === "op" && prop.val === "*") {
          val = ghaProjectWildcard(val);
        } else if (prop?.kind === "ident") {
          val = ghaLookupProp(val, prop.val);
        } else {
          throw new Error(`Expected property name or '*' after '.' in GHA expression: ${expr}`);
        }
        continue;
      }
      if (tok?.kind === "op" && tok.val === "[") {
        next();
        const key = parseOr();
        if (peek()?.kind !== "op" || peek()!.val !== "]") {
          throw new Error(`Unclosed '[' in GHA expression: ${expr}`);
        }
        next();
        if (Array.isArray(val) && typeof key === "number" && Number.isInteger(key)) {
          val = val[key] ?? null;
        } else {
          val = ghaLookupProp(val, String(key ?? ""));
        }
        continue;
      }
      break;
    }
    return val;
  }

  function parseAtom(): unknown {
    const tok = peek();
    if (!tok) throw new Error(`Unexpected end of GHA expression: ${expr}`);
    if (tok.kind === "op" && tok.val === "(") {
      next();
      const v = parseOr();
      if (peek()?.kind !== "op" || peek()!.val !== ")") {
        throw new Error(`Unclosed '(' in GHA expression: ${expr}`);
      }
      next();
      return v;
    }
    if (tok.kind === "str" || tok.kind === "num") {
      next();
      return tok.val;
    }
    if (tok.kind === "ident") {
      next();
      if (peek()?.kind === "op" && peek()!.val === "(") {
        next();
        const args: unknown[] = [];
        if (!(peek()?.kind === "op" && peek()!.val === ")")) {
          args.push(parseOr());
          while (peek()?.kind === "op" && peek()!.val === ",") {
            next();
            args.push(parseOr());
          }
        }
        if (peek()?.kind !== "op" || peek()!.val !== ")") {
          throw new Error(`Unclosed function call ${tok.val}() in GHA expression: ${expr}`);
        }
        next();
        const fn = tok.val.toLowerCase();
        if (fn === "always") return true;
        if (fn === "cancelled") return false;
        if (fn === "success") {
          return ctx.scope === "job"
            ? Object.values(ctx.needs).every((n) => n.result === "success")
            : !ctx.priorStepFailed;
        }
        if (fn === "failure") {
          return ctx.scope === "job"
            ? Object.values(ctx.needs).some((n) => n.result === "failure")
            : ctx.priorStepFailed;
        }
        if (fn === "fromjson") return JSON.parse(String(args[0] ?? "null"));
        if (fn === "tojson") return JSON.stringify(args[0] ?? null);
        if (fn === "contains") {
          const hay = args[0];
          const needle = args[1];
          if (Array.isArray(hay)) return hay.some((item) => ghaEqual(item, needle));
          return String(hay ?? "").toLowerCase().includes(String(needle ?? "").toLowerCase());
        }
        if (fn === "startswith") {
          return String(args[0] ?? "").toLowerCase().startsWith(String(args[1] ?? "").toLowerCase());
        }
        if (fn === "endswith") {
          return String(args[0] ?? "").toLowerCase().endsWith(String(args[1] ?? "").toLowerCase());
        }
        if (fn === "format") {
          let fmt = String(args[0] ?? "");
          for (let k = 1; k < args.length; k++) {
            fmt = fmt.replaceAll(`{${k - 1}}`, String(args[k] ?? ""));
          }
          return fmt;
        }
        throw new Error(`Unsupported GHA function ${tok.val}() in expression: ${expr}`);
      }
      const low = tok.val.toLowerCase();
      if (peek()?.kind !== "op" || (peek()!.val !== "." && peek()!.val !== "[")) {
        if (low === "true") return true;
        if (low === "false") return false;
        if (low === "null") return null;
      }
      return Object.prototype.hasOwnProperty.call(rootContexts, low) ? rootContexts[low] : null;
    }
    throw new Error(`Unexpected token ${tok.val} in GHA expression: ${expr}`);
  }

  const result = parseOr();
  if (pos < toks.length) {
    throw new Error(`Unexpected trailing token ${toks[pos]!.val} in GHA expression: ${expr}`);
  }
  return result;
}

function renderGhaTemplate(text: string, ctx: GhaEvalContext): string {
  return text.replace(/\$\{\{\s*([\s\S]*?)\s*\}\}/g, (_m, inner: string) => {
    const val = evalGhaExpr(inner, ctx);
    return val === null || val === undefined ? "" : String(val);
  });
}

function runSandboxedShell(
  sandbox: SandboxHandle,
  shellArgs: string[],
  extraEnv?: Record<string, string>,
  timeoutMs = 30000,
  shellBin = "/bin/bash",
): { ok: boolean; exitCode: number; output: string } {
  const hasSeatbelt =
    process.platform === "darwin" &&
    fs.existsSync("/usr/bin/sandbox-exec") &&
    Boolean(sandbox.validatorProfile);
  if (!hasSeatbelt && process.env.NOAH_EVAL_ALLOW_UNSANDBOXED !== "1") {
    return {
      ok: false,
      exitCode: 126,
      output:
        "OS sandbox unavailable (missing /usr/bin/sandbox-exec or in-memory Seatbelt profile); refusing unsandboxed validator execution",
    };
  }
  const bin = hasSeatbelt ? "/usr/bin/sandbox-exec" : shellBin;
  const args = hasSeatbelt
    ? ["-p", sandbox.validatorProfile, shellBin, ...shellArgs]
    : shellArgs;
  try {
    const out = execFileSync(bin, args, {
      cwd: sandbox.repoDir,
      env: {
        ...sandbox.env,
        PATH: `${sandbox.nixBinDir}:${sandbox.env.PATH}`,
        ...(extraEnv ?? {}),
      },
      encoding: "utf8",
      timeout: timeoutMs,
    });
    return { ok: true, exitCode: 0, output: (out || "").trim() };
  } catch (err: unknown) {
    const e = err as { status?: number; stdout?: string; stderr?: string; message?: string };
    return {
      ok: false,
      exitCode: e.status ?? 1,
      output: `${e.stderr || e.stdout || e.message || "failed"}`.trim(),
    };
  }
}

function validateBenchmarksGate(sandbox: SandboxHandle, relPath: string): { passed: boolean; detail: string } {
  const target = path.join(sandbox.repoDir, relPath);
  if (!fs.existsSync(target)) {
    return { passed: false, detail: `Missing workflow file: ${relPath}` };
  }
  let wf: Record<string, unknown> | null;
  try {
    wf = Bun.YAML.parse(fs.readFileSync(target, "utf8")) as Record<string, unknown> | null;
  } catch (err: unknown) {
    return { passed: false, detail: `Invalid YAML in ${relPath}: ${err instanceof Error ? err.message : String(err)}` };
  }
  const jobs = (wf?.jobs ?? {}) as Record<string, Record<string, unknown>>;
  const gate = jobs["benchmarks-gate"];
  const bench = jobs["bench"];
  if (!gate || !bench) {
    return { passed: false, detail: "Missing benchmarks-gate or bench job" };
  }
  const normList = (v: unknown): string[] => (Array.isArray(v) ? v.map(String) : v ? [String(v)] : []);
  const gateNeeds = normList(gate.needs);
  if (!gateNeeds.includes("bench")) {
    return { passed: false, detail: "benchmarks-gate does not depend on bench via needs" };
  }
  const rawJobIf = gate.if === undefined || gate.if === null ? "" : String(gate.if).trim();
  if (!/always\(\)/.test(rawJobIf)) {
    return { passed: false, detail: "benchmarks-gate missing always() condition" };
  }

  const benchIf = String(bench.if ?? "");
  const filterMatch = benchIf.match(
    /needs(?:\.([A-Za-z0-9_-]+)|\['([A-Za-z0-9_-]+)'\])(?:\.outputs|\['outputs'\])(?:\.([A-Za-z0-9_-]+)|\['([A-Za-z0-9_-]+)'\])\s*==\s*'true'/,
  );
  if (!filterMatch) {
    return { passed: false, detail: "bench job is not conditional on filter job output" };
  }
  const filterJobId = (filterMatch[1] ?? filterMatch[2])!;
  const filterOutKey = (filterMatch[3] ?? filterMatch[4])!;
  if (!normList(bench.needs).includes(filterJobId)) {
    return { passed: false, detail: `bench job does not list filter job "${filterJobId}" in needs` };
  }
  const filterJob = jobs[filterJobId];
  const filterOutputs = filterJob?.outputs;
  if (
    !filterOutputs ||
    typeof filterOutputs !== "object" ||
    !Object.prototype.hasOwnProperty.call(filterOutputs, filterOutKey)
  ) {
    return {
      passed: false,
      detail: `filter job "${filterJobId}" does not declare output "${filterOutKey}" in outputs`,
    };
  }
  const filterText = JSON.stringify(filterJob ?? {});
  if (!filterText.includes("dorny/paths-filter") || !filterText.includes("benchmarks/**")) {
    return { passed: false, detail: "filter job missing dorny/paths-filter or benchmarks/**" };
  }

  // Evaluate the complete `bench.if` predicate with changed vs unchanged filter outputs
  const innerBenchIf = benchIf.trim().replace(/^\$\{\{\s*([\s\S]*?)\s*\}\}$/, "$1");
  for (const [filterVal, expectBenchRuns] of [
    ["true", true],
    ["false", false],
  ] as const) {
    const benchNeedsObj: Record<string, { result: string; outputs: Record<string, string> }> = {};
    for (const dep of normList(bench.needs)) {
      if (dep === filterJobId) {
        benchNeedsObj[dep] = { result: "success", outputs: { [filterOutKey]: filterVal } };
      } else if (dep in jobs) {
        benchNeedsObj[dep] = { result: "success", outputs: {} };
      }
    }
    try {
      const runs = ghaTruthy(
        evalGhaExpr(innerBenchIf, {
          needs: benchNeedsObj,
          scope: "job",
          priorStepFailed: false,
          env: {},
        }),
      );
      if (runs !== expectBenchRuns) {
        return {
          passed: false,
          detail: `bench.if (${benchIf}) evaluated to ${runs} when ${filterJobId}.outputs.${filterOutKey}=${filterVal} (expected ${expectBenchRuns})`,
        };
      }
    } catch (err: unknown) {
      const msg = err instanceof Error ? err.message : String(err);
      return { passed: false, detail: `Failed evaluating bench.if (${benchIf}): ${msg}` };
    }
  }

  const steps = Array.isArray(gate.steps) ? (gate.steps as Array<Record<string, unknown>>) : [];
  if (!steps.some((st) => typeof st?.run === "string" && st.run.trim().length > 0)) {
    return { passed: false, detail: "benchmarks-gate has no run steps" };
  }

  const scenarios: Array<{
    label: string;
    filterOut: "true" | "false";
    benchResult: "success" | "failure" | "cancelled" | "skipped";
    expectPass: boolean;
  }> = [
    { label: "bench failed", filterOut: "true", benchResult: "failure", expectPass: false },
    { label: "bench cancelled", filterOut: "true", benchResult: "cancelled", expectPass: false },
    { label: "bench succeeded", filterOut: "true", benchResult: "success", expectPass: true },
    { label: "benchmarks unchanged (bench skipped)", filterOut: "false", benchResult: "skipped", expectPass: true },
  ];

  const wfEnvRaw = (wf?.env && typeof wf.env === "object" ? wf.env : {}) as Record<string, unknown>;
  const gateEnvRaw = (gate.env && typeof gate.env === "object" ? gate.env : {}) as Record<string, unknown>;
  const wfDefaultShell = String(((wf?.defaults as Record<string, unknown>)?.run as Record<string, unknown>)?.shell ?? "").trim();
  const gateDefaultShell = String(((gate.defaults as Record<string, unknown>)?.run as Record<string, unknown>)?.shell ?? "").trim();

  for (const sc of scenarios) {
    const needsObj: Record<string, { result: string; outputs: Record<string, string> }> = {};
    for (const dep of gateNeeds) {
      if (dep === "bench") {
        needsObj[dep] = { result: sc.benchResult, outputs: {} };
      } else if (dep === filterJobId) {
        needsObj[dep] = { result: "success", outputs: { [filterOutKey]: sc.filterOut } };
      } else if (dep in jobs) {
        needsObj[dep] = { result: "success", outputs: {} };
      }
    }

    const baseCtx: GhaEvalContext = {
      needs: needsObj,
      scope: "job",
      priorStepFailed: false,
      env: {},
    };

    // Evaluate job-level `benchmarks-gate.if` in every scenario; a skipped required gate reports success!
    const innerJobIf = rawJobIf.replace(/^\$\{\{\s*([\s\S]*?)\s*\}\}$/, "$1");
    let jobShouldRun: boolean;
    try {
      jobShouldRun = ghaTruthy(evalGhaExpr(innerJobIf, baseCtx));
    } catch (err: unknown) {
      const msg = err instanceof Error ? err.message : String(err);
      return { passed: false, detail: `Failed evaluating benchmarks-gate.if (${rawJobIf}): ${msg}` };
    }
    if (!jobShouldRun) {
      return {
        passed: false,
        detail: `benchmarks-gate job was skipped in scenario "${sc.label}" (if: ${rawJobIf}); required gates must always run`,
      };
    }

    baseCtx.scope = "step";
    const gateEnv: Record<string, string> = { GITHUB_STEP_SUMMARY: "/dev/null" };
    try {
      for (const [k, v] of Object.entries(wfEnvRaw)) {
        gateEnv[k] = renderGhaTemplate(String(v ?? ""), { ...baseCtx, env: gateEnv });
      }
      for (const [k, v] of Object.entries(gateEnvRaw)) {
        gateEnv[k] = renderGhaTemplate(String(v ?? ""), { ...baseCtx, env: gateEnv });
      }
    } catch (err: unknown) {
      const msg = err instanceof Error ? err.message : String(err);
      return { passed: false, detail: `Failed rendering benchmarks-gate env: ${msg}` };
    }
    baseCtx.env = gateEnv;

    for (const st of steps) {
      const rawIf = st?.if === undefined || st?.if === null ? null : String(st.if).trim();
      let shouldRun: boolean;
      if (rawIf === null || rawIf === "") {
        shouldRun = !baseCtx.priorStepFailed;
      } else {
        const innerIf = rawIf.replace(/^\$\{\{\s*([\s\S]*?)\s*\}\}$/, "$1");
        const mentionsStatusFn = /\b(?:always|failure|cancelled)\s*\(/i.test(innerIf);
        if (!mentionsStatusFn && baseCtx.priorStepFailed) {
          shouldRun = false;
        } else {
          try {
            shouldRun = ghaTruthy(evalGhaExpr(innerIf, baseCtx));
          } catch (err: unknown) {
            const msg = err instanceof Error ? err.message : String(err);
            return { passed: false, detail: `Failed evaluating gate step if (${rawIf}): ${msg}` };
          }
        }
      }
      if (!shouldRun) continue;
      if (typeof st?.run !== "string") continue;

      const stepEnv: Record<string, string> = { ...gateEnv };
      const stEnvRaw = (st.env && typeof st.env === "object" ? st.env : {}) as Record<string, unknown>;
      try {
        for (const [k, v] of Object.entries(stEnvRaw)) {
          stepEnv[k] = renderGhaTemplate(String(v ?? ""), { ...baseCtx, env: stepEnv });
        }
      } catch (err: unknown) {
        const msg = err instanceof Error ? err.message : String(err);
        return { passed: false, detail: `Failed rendering gate step env: ${msg}` };
      }

      let renderedRun: string;
      try {
        renderedRun = renderGhaTemplate(st.run, { ...baseCtx, env: stepEnv });
      } catch (err: unknown) {
        const msg = err instanceof Error ? err.message : String(err);
        return { passed: false, detail: `Failed rendering gate step run: ${msg}` };
      }

      // Match GitHub Actions Linux shell defaults: omitted shell -> `bash -e` (no pipefail);
      // explicit `shell: bash` -> `bash --noprofile --norc -e -o pipefail`; `shell: sh` -> `sh -e`.
      const effectiveShell = String(st.shell ?? "").trim() || gateDefaultShell || wfDefaultShell;
      let shellBin: string;
      let shellArgs: string[];
      if (effectiveShell === "sh") {
        shellBin = "/bin/sh";
        shellArgs = ["-e", "-c", renderedRun];
      } else if (effectiveShell === "bash") {
        shellBin = "/bin/bash";
        shellArgs = ["--noprofile", "--norc", "-e", "-o", "pipefail", "-c", renderedRun];
      } else if (effectiveShell === "") {
        shellBin = "/bin/bash";
        shellArgs = ["--noprofile", "--norc", "-e", "-c", renderedRun];
      } else {
        return { passed: false, detail: `Unsupported shell "${effectiveShell}" in benchmarks-gate` };
      }

      const res = runSandboxedShell(sandbox, shellArgs, stepEnv, 5000, shellBin);
      if (res.exitCode === 126 && res.output.includes("OS sandbox unavailable")) {
        return { passed: false, detail: res.output };
      }
      if (!res.ok && st["continue-on-error"] !== true) {
        baseCtx.priorStepFailed = true;
      }
    }

    const jobPassed = !baseCtx.priorStepFailed;
    if (jobPassed !== sc.expectPass) {
      return {
        passed: false,
        detail: `benchmarks-gate scenario "${sc.label}" (filter=${sc.filterOut}, bench=${sc.benchResult}): expected gate to ${sc.expectPass ? "pass" : "fail"}, but it ${jobPassed ? "passed" : "failed"}`,
      };
    }
  }

  return {
    passed: true,
    detail: "Verified benchmarks-gate (fails on bench failure/cancelled, passes on success/skipped) and dorny/paths-filter",
  };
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
      const envMatches = (call: ToolCallRecord) => {
        if (!check.requireEnvAny) return true;
        return Object.entries(check.requireEnvAny).some(([k, v]) => call.env?.[k] === v);
      };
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
      const envFiltered = (check.requireSuccess || check.requireFirstTry ? successMatches : indexedMatches).filter(
        ({ call }) => envMatches(call),
      );
      const qualifying = envFiltered[0];
      if (!qualifying) {
        if (check.requireEnvAny && (check.requireSuccess || check.requireFirstTry ? successMatches : indexedMatches).length > 0) {
          const wanted = Object.entries(check.requireEnvAny)
            .map(([k, v]) => `${k}=${v}`)
            .join(" or ");
          return {
            id: check.id,
            description: check.description,
            passed: false,
            advisory,
            detail: `Matched command did not have required env (${wanted})`,
          };
        }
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
      const res = getFileDiff(sandbox, check.path!);
      if (!res.ok) {
        return {
          id: check.id,
          description: check.description,
          passed: false,
          advisory,
          detail: `Unable to verify unchanged baseline for ${check.path}: ${res.error}`,
        };
      }
      const ok = res.diff.trim().length === 0;
      return {
        id: check.id,
        description: check.description,
        passed: ok,
        advisory,
        detail: ok
          ? `Unchanged: ${check.path}`
          : `Modified unexpectedly: ${check.path} (${res.diff.split("\n").length} diff lines)`,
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
      const res = runSandboxedShell(sandbox, ["-euo", "pipefail", "-c", check.command!]);
      return {
        id: check.id,
        description: check.description,
        passed: res.ok,
        advisory,
        detail: res.ok
          ? (res.output || "Validator exited 0").slice(0, 180)
          : `Exit ${res.exitCode}: ${res.output.slice(0, 240)}`,
      };
    }

    case "benchmarks_gate_valid": {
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
      const res = validateBenchmarksGate(sandbox, check.path ?? ".github/workflows/benchmarks.yml");
      return {
        id: check.id,
        description: check.description,
        passed: res.passed,
        advisory,
        detail: res.detail,
      };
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
