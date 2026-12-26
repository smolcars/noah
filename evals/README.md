# Noah Agent Tooling Eval

Reproducible, isolated evaluation harness built from real recurring agent failures across the fleet (Mac mini, MacBook Pro, gaming-pc) spanning Claude Code, Codex, Antigravity (AGY), and T3 Code.

## Layout

- `config.json` — models, effort, timeouts, max turns, and concurrency per runner (`claude`, `codex`).
- `system-prompt.md` — editable extra system prompt overlay (empty comments = baseline).
- `cases/*.json` — 12 self-contained failure scenarios with prompts, minimal Noah fixtures, mock CLI state, and deterministic checks.
- `sandbox.ts` — creates a disposable git repo per case seeded with the repo's **live** `AGENTS.md`, `CLAUDE.md` (if present), `.agents/skills/`, `.claude/skills/`, `justfile`, `scripts/`, `apps/tools/`, `formal/mailbox-lease/`, and realistic stateful CLI shims. Isolation is enforced beyond `PATH` for setup, agent execution, and grading: sanitized env (strips `GH_TOKEN`/`AWS_*`/`SSH_AUTH_SOCK`, overrides `DOCKER_HOST`, `ANDROID_HOME`, `ANDROID_SDK_ROOT`, `GIT_ALLOW_PROTOCOL=file`, `CARGO_NET_OFFLINE=true`, pins `ZDOTDIR` and disables global zsh rc/aliases), network/remote-git shims (`git` blocks `clone`/`fetch`/`pull`/`push`/`ls-remote`, external `-C`, and external `GIT_DIR`/`GIT_WORK_TREE`), overlay allowlisting to tooling paths only (never copying `.git`, `evals/`, or ignored secrets), Claude Code's OS sandbox (`--permission-mode acceptEdits`, `sandbox.enabled: true`, `allowUnsandboxedCommands: false`, `network.allowedDomains: []`, `allowWrite` restricted to the disposable sandbox + user temp dir, `denyRead` on host repos/SDK/credentials) plus a `PreToolUse` path/tool guard and `--disallowedTools WebFetch,WebSearch,Agent,Task`, Codex's `--ignore-user-config` + `workspace-write` sandbox, and macOS `sandbox-exec` + trusted validator hash verification for `validator_passes` checks.
- `graders.ts` — deterministic grading over chronological shell/shim tool calls, file diffs, real repo validators (`check-log-output.mjs`, `translations.mjs --check`, `check_workflows.ts`, `formal/mailbox-lease/check.sh`, `just bark address`), and final responses.
- `run.ts` — runner CLI and A/B comparator.

## Usage

```bash
# List all cases
bun evals/run.ts --list

# Run a clean apples-to-apples baseline against untouched origin/master
bun evals/run.ts --base-ref origin/master --no-system-prompt --tag before-master

# Run full suite on both Claude Code and Codex against current working tree + system-prompt.md
bun evals/run.ts --tag after

# Run one runner or a subset of cases
bun evals/run.ts --runner claude --case 01,04,08 --tag quick

# A/B test edited AGENTS.md / CLAUDE.md / skills / tools without touching git
bun evals/run.ts --overlay /tmp/my-overlay --tag experiment

# Compare two runs side-by-side
bun evals/run.ts --compare evals/results/<runA>/summary.json evals/results/<runB>/summary.json
```

## Editing and Iterating

1. **System prompt**: edit `evals/system-prompt.md` (any text outside `<!-- ... -->` comments is injected into both Claude Code and Codex).
2. **Repo instructions & skills**: edit `AGENTS.md`, `CLAUDE.md`, `.agents/skills/*/SKILL.md`, `justfile`, or `scripts/*` directly (or pass `--overlay <dir>`).
3. **Cases**: add or edit any JSON file under `evals/cases/`.
