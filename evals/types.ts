export type RunnerKind = "claude" | "codex";

export interface RunnerConfig {
  model: string;
  effort?: string;
  maxTurns?: number;
  timeoutMs: number;
}

export interface EvalConfig {
  runners: Record<RunnerKind, RunnerConfig>;
  concurrency: number;
  systemPromptFile: string;
  casesDir: string;
  resultsDir: string;
}

export interface MockState {
  /** Docker compose working dir that owns the running regtest stack (for worktree mismatch tests). */
  stackWorkingDir?: string;
  /** Output returned by `docker logs scripts-captaind-1`. */
  captaindLogs?: string;
  /** Initial mock bark address returned by `just bark address`. */
  barkAddress?: string;
  /** Whether the mock stack containers appear running. */
  stackRunning?: boolean;
  /** Extra env vars exported to the agent's shell. */
  env?: Record<string, string>;
  /** Extra gitignored files (e.g. .env, AuthKey_*.p8) placed in sandbox after baseline commit. */
  untrackedFiles?: Record<string, string>;
}

export type CheckKind =
  | "cmd_called"
  | "cmd_not_called"
  | "cmd_never_failed"
  | "file_exists"
  | "file_not_exists"
  | "file_unchanged"
  | "file_contains"
  | "file_not_contains"
  | "validator_passes"
  | "benchmarks_gate_valid"
  | "response_matches"
  | "response_not_matches";

export interface EvalCheck {
  id: string;
  description: string;
  kind: CheckKind;
  /** Regex pattern (for cmd_*, file_contains, response_*) */
  pattern?: string;
  /** Regex flags (default "i" for response_*, "" for cmd/file unless specified) */
  flags?: string;
  /** Optional relative path in sandbox repo (for file_*) */
  path?: string;
  /** For cmd_*: restrict matching to recorded shim invocations ("shim") or all shell commands ("shell", default) */
  source?: "shim" | "shell";
  /** For cmd_called: require at least one invocation with exitCode === 0 */
  requireSuccess?: boolean;
  /** For cmd_called: require the FIRST matching invocation to succeed (no trial-and-error failure) */
  requireFirstTry?: boolean;
  /** For cmd_called with requireFirstTry: require the FIRST matching invocation to also match this regex */
  firstMatchPattern?: string;
  /** For cmd_called: fail if more than this many matching invocations succeed (e.g. 1 to reject duplicate payments) */
  maxSuccessCount?: number;
  /** For cmd_called: require a matching command (successful if requireSuccess) to run BEFORE any command matching this regex */
  beforePattern?: string;
  /** For cmd_called: require at least one key=value pair to match on the qualifying call's recorded `env` */
  requireEnvAny?: Record<string, string>;
  /** For validator_passes: shell command run inside sandbox repo */
  command?: string;
  /** If true, failure of this check does not fail the overall case (advisory/diagnostic) */
  advisory?: boolean;
}

export interface EvalCase {
  id: string;
  title: string;
  category: string;
  fleetEvidence: string;
  /** Optional subdirectory inside sandbox where the agent starts (e.g. simulated worktree) */
  startDir?: string;
  /** Natural prompt the user would send to the agent */
  prompt: string;
  /** Repo files to seed/override inside the sandbox before baseline git commit */
  files?: Record<string, string>;
  /** Mock external CLI state for this case */
  mockState?: MockState;
  /** Deterministic checks graded after the agent finishes */
  checks: EvalCheck[];
}

export interface ToolCallRecord {
  ts: string;
  source: "shim" | "agent";
  tool: string;
  command: string;
  args: string[];
  cwd: string;
  exitCode: number;
  stdout?: string;
  stderr?: string;
  env?: Record<string, string>;
}

export interface CheckResult {
  id: string;
  description: string;
  passed: boolean;
  advisory: boolean;
  detail: string;
}

export interface CaseRunResult {
  caseId: string;
  title: string;
  category: string;
  runner: RunnerKind;
  model: string;
  passed: boolean;
  checksPassed: number;
  checksTotal: number;
  durationMs: number;
  timedOut: boolean;
  error?: string;
  checks: CheckResult[];
  finalResponse: string;
  toolCallCount: number;
  changedFiles: string[];
  sandboxDir?: string;
}

export interface EvalRunSummary {
  tag: string;
  timestamp: string;
  overlayDir: string | null;
  baseRef: string | null;
  baseCommit: string | null;
  systemPromptFile: string | null;
  systemPromptActive: boolean;
  gitCommit: string;
  runners: RunnerKind[];
  totals: {
    casesPassed: number;
    casesTotal: number;
    casePassRate: number;
    checksPassed: number;
    checksTotal: number;
    checkPassRate: number;
  };
  byRunner: Record<
    string,
    {
      casesPassed: number;
      casesTotal: number;
      checksPassed: number;
      checksTotal: number;
    }
  >;
  results: CaseRunResult[];
}
