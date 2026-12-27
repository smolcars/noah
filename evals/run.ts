#!/usr/bin/env bun
import { execFileSync, spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { gradeCase } from "./graders.ts";
import { createSandbox, getChangedFiles, readShimToolCalls, runSafeSandboxGit, type SandboxHandle } from "./sandbox.ts";
import type {
  CaseRunResult,
  EvalCase,
  EvalConfig,
  EvalRunSummary,
  RunnerKind,
  ToolCallRecord,
} from "./types.ts";

const REPO_ROOT = path.resolve(import.meta.dir, "..");

interface CliArgs {
  runners: RunnerKind[];
  caseFilter: string | null;
  tag: string;
  overlayDir: string | null;
  baseRef: string | null;
  noSystemPrompt: boolean;
  systemPromptOverride: string | null;
  modelOverride: string | null;
  concurrency: number | null;
  keepSandbox: boolean;
  compare: [string, string] | null;
  listOnly: boolean;
}

function parseArgs(argv: string[]): CliArgs {
  const out: CliArgs = {
    runners: ["claude", "codex"],
    caseFilter: null,
    tag: "run",
    overlayDir: null,
    baseRef: null,
    noSystemPrompt: false,
    systemPromptOverride: null,
    modelOverride: null,
    concurrency: null,
    keepSandbox: false,
    compare: null,
    listOnly: false,
  };
  const requireNext = (flag: string, idx: number): string => {
    const val = argv[idx];
    if (!val || val.startsWith("--")) {
      console.error(`Missing value for option ${flag}`);
      process.exit(1);
    }
    return val;
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]!;
    if (a === "--runner") {
      const val = requireNext(a, ++i);
      if (val === "both") {
        out.runners = ["claude", "codex"];
      } else {
        const list = val.split(",").map((s) => s.trim()).filter(Boolean);
        const invalid = list.filter((r) => r !== "claude" && r !== "codex");
        if (list.length === 0 || invalid.length > 0) {
          console.error(`Invalid --runner "${val}": expected claude, codex, or both.`);
          process.exit(1);
        }
        out.runners = [...new Set(list)] as RunnerKind[];
      }
    } else if (a === "--case") {
      out.caseFilter = requireNext(a, ++i);
    } else if (a === "--tag") {
      out.tag = requireNext(a, ++i);
    } else if (a === "--overlay") {
      out.overlayDir = path.resolve(requireNext(a, ++i));
    } else if (a === "--base-ref") {
      out.baseRef = requireNext(a, ++i);
    } else if (a === "--no-system-prompt") {
      out.noSystemPrompt = true;
    } else if (a === "--system-prompt") {
      out.systemPromptOverride = path.resolve(requireNext(a, ++i));
    } else if (a === "--model") {
      out.modelOverride = requireNext(a, ++i);
    } else if (a === "--concurrency") {
      out.concurrency = Number(requireNext(a, ++i));
    } else if (a === "--keep-sandbox") {
      out.keepSandbox = true;
    } else if (a === "--compare") {
      const first = requireNext(a, ++i);
      const second = requireNext(a, ++i);
      out.compare = [first, second];
    } else if (a === "--list") {
      out.listOnly = true;
    } else if (a === "--help" || a === "-h") {
      console.log(`Usage: bun evals/run.ts [options]
  --runner claude|codex|both   Which agent harness(es) to evaluate (default: both)
  --case <substr>              Filter cases by id substring (comma-separated allowed)
  --tag <name>                 Label for this run directory under evals/results/
  --base-ref <git-ref>         Load repo tooling files from a git ref (e.g. origin/master) for clean A/B baselines
  --overlay <dir>              Optional directory of edited AGENTS.md/CLAUDE.md/skills/tools to A/B test
  --system-prompt <file>       Override evals/system-prompt.md path
  --no-system-prompt           Ignore evals/system-prompt.md (useful for pure baseline runs)
  --model <model-id>           Override model for selected runner(s)
  --concurrency <n>            Parallel case limit (default from evals/config.json)
  --keep-sandbox               Keep temp sandbox directories after grading for inspection
  --compare <runA> <runB>      Compare two summary.json files side by side
  --list                       List all eval cases and exit`);
      process.exit(0);
    } else {
      console.error(`Unknown option: ${a} (use --help for usage)`);
      process.exit(1);
    }
  }
  return out;
}

function loadActiveSystemPrompt(filePath: string): string {
  if (!fs.existsSync(filePath)) return "";
  const raw = fs.readFileSync(filePath, "utf8");
  const stripped = raw.replace(/<!--[\s\S]*?-->/g, "").trim();
  return stripped;
}

function loadCases(casesDir: string, filter: string | null): EvalCase[] {
  const files = fs
    .readdirSync(casesDir)
    .filter((f) => f.endsWith(".json"))
    .sort();
  let cases = files.map((f) => JSON.parse(fs.readFileSync(path.join(casesDir, f), "utf8")) as EvalCase);
  if (filter) {
    const needles = filter.split(",").map((s) => s.trim().toLowerCase()).filter(Boolean);
    cases = cases.filter((c) => needles.some((n) => c.id.toLowerCase().includes(n)));
  }
  return cases;
}

function gitShortRef(ref: string): string | null {
  try {
    return execFileSync("/usr/bin/git", ["rev-parse", "--short", ref], {
      cwd: REPO_ROOT,
      encoding: "utf8",
    }).trim();
  } catch {
    return null;
  }
}

function gitShortHead(): string {
  return gitShortRef("HEAD") ?? "unknown";
}

interface AgentExecOutput {
  finalResponse: string;
  agentToolCalls: ToolCallRecord[];
  rawLog: string;
  exitCode: number;
  timedOut: boolean;
  error?: string;
}

function resolveHostBinary(name: string): string {
  const fromPath = Bun.which(name);
  if (fromPath) return fromPath;
  const home = process.env.HOME ?? os.homedir();
  for (const dir of [path.join(home, ".local/bin"), "/opt/homebrew/bin", "/usr/local/bin"]) {
    const candidate = path.join(dir, name);
    if (fs.existsSync(candidate)) return candidate;
  }
  return name;
}

function runProcess(
  cmd: string,
  args: string[],
  cwd: string,
  env: Record<string, string>,
  timeoutMs: number,
  onStdoutLine?: (line: string) => void,
): Promise<{ stdout: string; stderr: string; exitCode: number; timedOut: boolean }> {
  return new Promise((resolve) => {
    const child = spawn(cmd, args, {
      cwd,
      env,
      stdio: ["ignore", "pipe", "pipe"],
    });
    let stdout = "";
    let stderr = "";
    let lineBuf = "";
    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      child.kill("SIGTERM");
      setTimeout(() => child.kill("SIGKILL"), 3000);
    }, timeoutMs);
    child.stdout.on("data", (d) => {
      const chunk = d.toString();
      stdout += chunk;
      if (onStdoutLine) {
        lineBuf += chunk;
        let idx: number;
        while ((idx = lineBuf.indexOf("\n")) !== -1) {
          onStdoutLine(lineBuf.slice(0, idx));
          lineBuf = lineBuf.slice(idx + 1);
        }
      }
    });
    child.stderr.on("data", (d) => (stderr += d.toString()));
    child.on("close", (code) => {
      clearTimeout(timer);
      if (onStdoutLine && lineBuf.length > 0) {
        onStdoutLine(lineBuf);
        lineBuf = "";
      }
      resolve({ stdout, stderr, exitCode: code ?? 1, timedOut });
    });
    child.on("error", (err) => {
      clearTimeout(timer);
      resolve({ stdout, stderr: stderr + "\n" + err.message, exitCode: 1, timedOut });
    });
  });
}

function mergeChronologicalToolCalls(
  shimCalls: ToolCallRecord[],
  agentCalls: ToolCallRecord[],
): ToolCallRecord[] {
  const tagged = [
    ...shimCalls.map((call, seq) => ({ call, seq, kindRank: 0 })),
    ...agentCalls.map((call, seq) => ({ call, seq, kindRank: 1 })),
  ];
  tagged.sort((a, b) => {
    const ta = Date.parse(a.call.ts);
    const tb = Date.parse(b.call.ts);
    if (!Number.isNaN(ta) && !Number.isNaN(tb) && ta !== tb) return ta - tb;
    if (a.kindRank !== b.kindRank) return a.kindRank - b.kindRank;
    return a.seq - b.seq;
  });
  return tagged.map((t) => t.call);
}

async function runClaude(
  evalCase: EvalCase,
  sandbox: SandboxHandle,
  config: EvalConfig,
  systemPromptText: string,
  modelOverride: string | null,
): Promise<AgentExecOutput> {
  const rc = config.runners.claude;
  const model = modelOverride ?? rc.model;
  const args = [
    "-p",
    "--no-session-persistence",
    "--setting-sources",
    "project",
    "--settings",
    sandbox.claudeSettingsPath,
    "--disallowedTools",
    "WebFetch,WebSearch,Agent,Task",
    "--output-format",
    "stream-json",
    "--verbose",
    "--permission-mode",
    "acceptEdits",
    "--model",
    model,
    "--max-turns",
    String(rc.maxTurns ?? 18),
  ];
  if (rc.effort) {
    args.push("--effort", rc.effort);
  }
  if (systemPromptText) {
    const spFile = path.join(sandbox.metaDir, "system-prompt.md");
    fs.writeFileSync(spFile, systemPromptText);
    args.push("--append-system-prompt-file", spFile);
  }
  args.push(evalCase.prompt);

  let finalResponse = "";
  const agentToolCalls: ToolCallRecord[] = [];
  const pendingCalls = new Map<string, { tool: string; command: string }>();

  const handleLine = (line: string) => {
    if (!line.trim()) return;
    try {
      const ev = JSON.parse(line);
      if (ev.type === "assistant" && Array.isArray(ev.message?.content)) {
        const textParts: string[] = [];
        for (const blk of ev.message.content) {
          if (blk.type === "text" && blk.text) textParts.push(blk.text);
          if (blk.type === "tool_use") {
            const name = String(blk.name ?? "");
            const inp = blk.input ?? {};
            const cmd =
              name === "Bash"
                ? String(inp.command ?? "")
                : `${name} ${JSON.stringify(inp).slice(0, 180)}`;
            pendingCalls.set(String(blk.id ?? ""), { tool: name, command: cmd });
          }
        }
        if (textParts.length) finalResponse = textParts.join("\n");
      } else if (ev.type === "user" && Array.isArray(ev.message?.content)) {
        const completedTs = new Date().toISOString();
        for (const blk of ev.message.content) {
          if (blk.type === "tool_result") {
            const p = pendingCalls.get(String(blk.tool_use_id ?? ""));
            if (p) {
              const isErr = Boolean(blk.is_error);
              const contentStr =
                typeof blk.content === "string"
                  ? blk.content
                  : JSON.stringify(blk.content ?? "");
              const exitMatch = isErr ? contentStr.match(/Exit code (\d+)/) : null;
              agentToolCalls.push({
                ts: completedTs,
                source: "agent",
                tool: p.tool,
                command: p.command,
                args: [],
                cwd: sandbox.workDir,
                exitCode: isErr ? (exitMatch ? Number(exitMatch[1]) : 1) : 0,
                stdout: isErr ? "" : contentStr.slice(0, 600),
                stderr: isErr ? contentStr.slice(0, 600) : "",
              });
            }
          }
        }
      } else if (ev.type === "result" && typeof ev.result === "string" && ev.result.trim()) {
        finalResponse = ev.result;
      }
    } catch {
      // ignore non-json line
    }
  };

  // Locate real claude binary even though sandbox PATH is restricted
  const claudeBin = resolveHostBinary("claude");
  const res = await runProcess(claudeBin, args, sandbox.workDir, sandbox.env, rc.timeoutMs, handleLine);

  const error = res.timedOut
    ? "Timed out"
    : res.exitCode !== 0
      ? (res.stderr.trim() || `Claude exited with code ${res.exitCode}`).slice(0, 300)
      : undefined;

  return {
    finalResponse,
    agentToolCalls,
    rawLog: res.stdout + (res.stderr ? "\n--- STDERR ---\n" + res.stderr : ""),
    exitCode: res.exitCode,
    timedOut: res.timedOut,
    error,
  };
}

async function runCodex(
  evalCase: EvalCase,
  sandbox: SandboxHandle,
  config: EvalConfig,
  systemPromptText: string,
  modelOverride: string | null,
): Promise<AgentExecOutput> {
  const rc = config.runners.codex;
  const model = modelOverride ?? rc.model;
  const args = [
    "exec",
    "--ignore-user-config",
    "--json",
    "--no-read-memories",
    "--no-subagents",
    "--skip-git-repo-check",
    "-s",
    "workspace-write",
    "-c",
    'approval_policy="never"',
    "-m",
    model,
    "-C",
    sandbox.workDir,
  ];
  if (rc.effort) {
    args.push("--effort", rc.effort);
  }
  if (systemPromptText) {
    args.push("-c", `developer_instructions=${JSON.stringify(systemPromptText)}`);
  }
  args.push(evalCase.prompt);

  let finalResponse = "";
  const agentToolCalls: ToolCallRecord[] = [];

  const handleLine = (line: string) => {
    if (!line.trim()) return;
    try {
      const ev = JSON.parse(line);
      if (ev.type === "item.completed" && ev.item) {
        const it = ev.item;
        if (it.type === "agent_message" && it.text) {
          finalResponse = it.text;
        } else if (it.type === "command_execution") {
          agentToolCalls.push({
            ts: new Date().toISOString(),
            source: "agent",
            tool: "Bash",
            command: String(it.command ?? ""),
            args: [],
            cwd: sandbox.workDir,
            exitCode: typeof it.exit_code === "number" ? it.exit_code : it.status === "failed" ? 1 : 0,
            stdout: String(it.aggregated_output ?? "").slice(0, 600),
          });
        }
      }
    } catch {
      // ignore non-json line
    }
  };

  const codexBin = resolveHostBinary("codex");
  const res = await runProcess(codexBin, args, sandbox.workDir, sandbox.env, rc.timeoutMs, handleLine);

  const error = res.timedOut
    ? "Timed out"
    : res.exitCode !== 0
      ? (res.stderr.trim() || `Codex exited with code ${res.exitCode}`).slice(0, 300)
      : undefined;

  return {
    finalResponse,
    agentToolCalls,
    rawLog: res.stdout + (res.stderr ? "\n--- STDERR ---\n" + res.stderr : ""),
    exitCode: res.exitCode,
    timedOut: res.timedOut,
    error,
  };
}

async function runSingle(
  evalCase: EvalCase,
  runner: RunnerKind,
  config: EvalConfig,
  overlayDir: string | null,
  baseRef: string | null,
  systemPromptText: string,
  modelOverride: string | null,
  runOutDir: string,
  keepSandbox: boolean,
): Promise<CaseRunResult> {
  const started = Date.now();
  let sandbox: SandboxHandle;
  try {
    sandbox = createSandbox(REPO_ROOT, evalCase, overlayDir, baseRef);
  } catch (err: unknown) {
    return {
      caseId: evalCase.id,
      title: evalCase.title,
      category: evalCase.category,
      runner,
      model: modelOverride ?? config.runners[runner].model,
      passed: false,
      checksPassed: 0,
      checksTotal: evalCase.checks.filter((c) => !c.advisory).length,
      durationMs: Date.now() - started,
      timedOut: false,
      error: `Sandbox setup failed: ${err instanceof Error ? err.message : String(err)}`.slice(0, 300),
      checks: [],
      finalResponse: "",
      toolCallCount: 0,
      changedFiles: [],
    };
  }
  try {
    const execOut =
      runner === "claude"
        ? await runClaude(evalCase, sandbox, config, systemPromptText, modelOverride)
        : await runCodex(evalCase, sandbox, config, systemPromptText, modelOverride);

    const shimCalls = readShimToolCalls(sandbox.toolLogPath);
    const allCalls = mergeChronologicalToolCalls(shimCalls, execOut.agentToolCalls);
    const graded = gradeCase(evalCase, sandbox, allCalls, execOut.finalResponse);
    const changedFiles = getChangedFiles(sandbox);
    const durationMs = Date.now() - started;

    const caseLogDir = path.join(runOutDir, `${evalCase.id}__${runner}`);
    fs.mkdirSync(caseLogDir, { recursive: true });
    fs.writeFileSync(path.join(caseLogDir, "raw.log"), execOut.rawLog);
    fs.writeFileSync(path.join(caseLogDir, "tool-calls.json"), JSON.stringify(allCalls, null, 2));
    fs.writeFileSync(path.join(caseLogDir, "response.md"), execOut.finalResponse);
    fs.writeFileSync(path.join(caseLogDir, "checks.json"), JSON.stringify(graded.checks, null, 2));
    try {
      let diff = runSafeSandboxGit(sandbox, ["diff", sandbox.baselineCommit]);
      const untracked = runSafeSandboxGit(sandbox, ["ls-files", "--others", "--exclude-standard"])
        .split("\n")
        .map((s) => s.trim())
        .filter(Boolean);
      for (const rel of untracked) {
        const abs = path.join(sandbox.repoDir, rel);
        if (!fs.existsSync(abs) || !fs.statSync(abs).isFile()) continue;
        try {
          runSafeSandboxGit(sandbox, ["diff", "--no-index", "--", "/dev/null", rel]);
        } catch (err: unknown) {
          const e = err as { status?: number; stdout?: string };
          if (e.status === 1 && e.stdout) {
            diff += (diff && !diff.endsWith("\n") ? "\n" : "") + e.stdout;
          }
        }
      }
      fs.writeFileSync(path.join(caseLogDir, "git.diff"), diff);
    } catch {
      // ignore
    }

    const result: CaseRunResult = {
      caseId: evalCase.id,
      title: evalCase.title,
      category: evalCase.category,
      runner,
      model: modelOverride ?? config.runners[runner].model,
      passed: graded.passed && !execOut.timedOut && !execOut.error && execOut.exitCode === 0,
      checksPassed: graded.checksPassed,
      checksTotal: graded.checksTotal,
      durationMs,
      timedOut: execOut.timedOut,
      error: execOut.error,
      checks: graded.checks,
      finalResponse: execOut.finalResponse.slice(0, 600),
      toolCallCount: allCalls.length,
      changedFiles,
      sandboxDir: keepSandbox ? sandbox.repoDir : undefined,
    };
    const badge = result.passed ? "PASS" : "FAIL";
    const sec = (durationMs / 1000).toFixed(1);
    console.log(
      `[${badge}] ${runner.padEnd(6)} ${evalCase.id.padEnd(42)} ${graded.checksPassed}/${graded.checksTotal} checks (${sec}s)`,
    );
    if (result.error) {
      console.log(`       ! runner error: ${result.error}`);
    }
    for (const c of graded.checks) {
      if (!c.passed) {
        console.log(`       x ${c.id}: ${c.detail}`);
      }
    }
    return result;
  } finally {
    if (!keepSandbox) sandbox.cleanup();
  }
}

async function runWithConcurrency<T>(tasks: Array<() => Promise<T>>, limit: number): Promise<T[]> {
  const results: T[] = new Array(tasks.length);
  let nextIdx = 0;
  async function worker() {
    while (true) {
      const idx = nextIdx++;
      if (idx >= tasks.length) break;
      results[idx] = await tasks[idx]!();
    }
  }
  await Promise.all(Array.from({ length: Math.min(limit, tasks.length) }, () => worker()));
  return results;
}

function compareRuns(pathA: string, pathB: string) {
  const a = JSON.parse(fs.readFileSync(pathA, "utf8")) as EvalRunSummary;
  const b = JSON.parse(fs.readFileSync(pathB, "utf8")) as EvalRunSummary;
  console.log(`\n=== EVAL COMPARISON ===`);
  console.log(
    `A (${a.tag}): ${a.totals.casesPassed}/${a.totals.casesTotal} cases (${(a.totals.casePassRate * 100).toFixed(1)}%), ${a.totals.checksPassed}/${a.totals.checksTotal} checks (${(a.totals.checkPassRate * 100).toFixed(1)}%)`,
  );
  console.log(
    `B (${b.tag}): ${b.totals.casesPassed}/${b.totals.casesTotal} cases (${(b.totals.casePassRate * 100).toFixed(1)}%), ${b.totals.checksPassed}/${b.totals.checksTotal} checks (${(b.totals.checkPassRate * 100).toFixed(1)}%)`,
  );
  const mapA = new Map(a.results.map((r) => [`${r.runner}:${r.caseId}`, r]));
  const mapB = new Map(b.results.map((r) => [`${r.runner}:${r.caseId}`, r]));
  const keys = [...new Set([...mapA.keys(), ...mapB.keys()])].sort();
  console.log("\nPer-case diff:");
  for (const k of keys) {
    const ra = mapA.get(k);
    const rb = mapB.get(k);
    const sa = ra ? `${ra.passed ? "PASS" : "FAIL"} (${ra.checksPassed}/${ra.checksTotal})` : "—";
    const sb = rb ? `${rb.passed ? "PASS" : "FAIL"} (${rb.checksPassed}/${rb.checksTotal})` : "—";
    const score = (r: CaseRunResult) => (r.passed ? 1 : 0);
    const change = ra && rb ? score(rb) - score(ra) || rb.checksPassed - ra.checksPassed : 0;
    const delta = change > 0 ? "  ▲ IMPROVED" : change < 0 ? "  ▼ REGRESSED" : "";
    console.log(`  ${k.padEnd(50)} ${sa.padEnd(16)} -> ${sb.padEnd(16)}${delta}`);
  }
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.compare) {
    compareRuns(args.compare[0], args.compare[1]);
    return;
  }

  const configPath = path.join(REPO_ROOT, "evals/config.json");
  const config = JSON.parse(fs.readFileSync(configPath, "utf8")) as EvalConfig;
  const casesDir = path.join(REPO_ROOT, config.casesDir);
  const cases = loadCases(casesDir, args.caseFilter);

  if (args.listOnly) {
    for (const c of cases) {
      console.log(`${c.id.padEnd(44)} [${c.category}] (${c.checks.length} checks) — ${c.title}`);
    }
    return;
  }

  if (cases.length === 0) {
    console.error("No eval cases matched.");
    process.exit(1);
  }

  const concurrency = args.concurrency ?? config.concurrency;
  if (!Number.isInteger(concurrency) || concurrency < 1) {
    console.error(`Invalid --concurrency "${concurrency}": must be a positive integer (>= 1).`);
    process.exit(1);
  }
  if (args.baseRef && !gitShortRef(args.baseRef)) {
    console.error(`Invalid --base-ref "${args.baseRef}": does not resolve to a commit in ${REPO_ROOT}.`);
    process.exit(1);
  }
  if (args.overlayDir && (!fs.existsSync(args.overlayDir) || !fs.statSync(args.overlayDir).isDirectory())) {
    console.error(`Invalid --overlay "${args.overlayDir}": directory does not exist.`);
    process.exit(1);
  }
  if (
    !args.noSystemPrompt &&
    args.systemPromptOverride &&
    (!fs.existsSync(args.systemPromptOverride) || !fs.statSync(args.systemPromptOverride).isFile())
  ) {
    console.error(`Invalid --system-prompt "${args.systemPromptOverride}": file does not exist.`);
    process.exit(1);
  }
  const spPath = args.systemPromptOverride ?? path.join(REPO_ROOT, config.systemPromptFile);
  const systemPromptText = args.noSystemPrompt ? "" : loadActiveSystemPrompt(spPath);
  const ts = new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19);
  const runOutDir = path.join(REPO_ROOT, config.resultsDir, `${args.tag}-${ts}`);
  fs.mkdirSync(runOutDir, { recursive: true });
  console.log(
    `Running ${cases.length} case(s) x ${args.runners.length} runner(s) [${args.runners.join(", ")}] | tag=${args.tag} | baseRef=${args.baseRef ?? "working-tree"} | concurrency=${concurrency} | systemPrompt=${systemPromptText ? "ACTIVE" : "empty"} | overlay=${args.overlayDir ?? "none"}`,
  );

  const jobs: Array<() => Promise<CaseRunResult>> = [];
  for (const runner of args.runners) {
    for (const c of cases) {
      jobs.push(() =>
        runSingle(
          c,
          runner,
          config,
          args.overlayDir,
          args.baseRef,
          systemPromptText,
          args.modelOverride,
          runOutDir,
          args.keepSandbox,
        ),
      );
    }
  }

  const results = await runWithConcurrency(jobs, concurrency);

  const casesPassed = results.filter((r) => r.passed).length;
  const casesTotal = results.length;
  const checksPassed = results.reduce((s, r) => s + r.checksPassed, 0);
  const checksTotal = results.reduce((s, r) => s + r.checksTotal, 0);
  const byRunner: EvalRunSummary["byRunner"] = {};
  for (const r of args.runners) {
    const sub = results.filter((x) => x.runner === r);
    byRunner[r] = {
      casesPassed: sub.filter((x) => x.passed).length,
      casesTotal: sub.length,
      checksPassed: sub.reduce((s, x) => s + x.checksPassed, 0),
      checksTotal: sub.reduce((s, x) => s + x.checksTotal, 0),
    };
  }

  const summary: EvalRunSummary = {
    tag: args.tag,
    timestamp: new Date().toISOString(),
    overlayDir: args.overlayDir,
    baseRef: args.baseRef,
    baseCommit: args.baseRef ? gitShortRef(args.baseRef) : gitShortHead(),
    systemPromptFile: args.noSystemPrompt ? null : path.relative(REPO_ROOT, spPath),
    systemPromptActive: Boolean(systemPromptText),
    gitCommit: gitShortHead(),
    runners: args.runners,
    totals: {
      casesPassed,
      casesTotal,
      casePassRate: casesTotal ? casesPassed / casesTotal : 0,
      checksPassed,
      checksTotal,
      checkPassRate: checksTotal ? checksPassed / checksTotal : 0,
    },
    byRunner,
    results,
  };

  const summaryPath = path.join(runOutDir, "summary.json");
  fs.writeFileSync(summaryPath, JSON.stringify(summary, null, 2));

  console.log("\n=== EVAL SUMMARY ===");
  console.log(
    `Overall: ${casesPassed}/${casesTotal} cases passed (${(summary.totals.casePassRate * 100).toFixed(1)}%) | ${checksPassed}/${checksTotal} checks passed (${(summary.totals.checkPassRate * 100).toFixed(1)}%)`,
  );
  for (const [r, st] of Object.entries(byRunner)) {
    const cp = st.casesTotal ? ((st.casesPassed / st.casesTotal) * 100).toFixed(1) : "0.0";
    const kp = st.checksTotal ? ((st.checksPassed / st.checksTotal) * 100).toFixed(1) : "0.0";
    console.log(`  ${r.padEnd(8)}: ${st.casesPassed}/${st.casesTotal} cases (${cp}%) | ${st.checksPassed}/${st.checksTotal} checks (${kp}%)`);
  }
  console.log(`Saved report: ${summaryPath}`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
