# Where we are (2026-12-19)

## Waiting on the owner
- PR #499 (integrate/dec18 -> main, head 30651fb2): https://github.com/lumlaolao/spike-eval/pull/499
  Typing "go" in the session "spike-eval PR lander (Dec 18 landing)" merges it and deletes the merged branches; the
  helper then opens the follow-up PR and waits for a second "go". PR texts: branch pr-text/dec18.
- `autoCompactWindow` 1,000,000 in ~/.claude/settings.json; the Cloudflare plugin (25 skills in every agent).
- Text-grammar lane (drop, or full tier only as now); RL and harness-building environments (delete, or slow group as
  now); the scoring rule for a game lost to a model's context limit.
- Paid blocks (none approved): cache order about $1.13; reasoning effort about $1.70 (arms: low, medium = the
  provider default, high).

## The stack (each on top of the one before; all pushed)
| Branch | Head | Acceptance | Review |
|---|---|---|---|
| integrate/dec18 (PR #499) | 30651fb2 | full 22/22 | MEDIUM, nothing blocking |
| fix/unreadable-rows | 8ba1c157 | full 22/22 | LOW |
| fix/census-2 | e2e15418 | full 22/22; gauntlet 0 swallowed | not reviewed |
| feat/effort-and-context-limit | see `git log` | in progress | review of the original branch: 4 HIGH (below) |

## feat/effort-and-context-limit (worktree /home/user/wt-eff)
Reasoning effort as a named condition (`run_batch.py --reasoning-effort`) and the context-length refusal handling,
ported from perf/decision-cost-speed WITHOUT the hedge (no measurement behind it). Harness epoch 108.
Done: port, compile, the effort table corrected from OpenRouter's listing (max, xhigh, high, medium, low, none;
default medium), the Maven plugin fetch on a fresh machine.
Open, from the review of e60f7ebc:
- H2 `roomLeft` does not parse the refusal wording on record (docs/harness/PUZZLE-COMPARISON.md, the Kimi row:
  "maximum context length is 262144 tokens. However, you requested 231648 output tokens and your prompt contains at
  least 30497") nor OpenAI's "requested N tokens (X in the messages, Y in the completion)". Fixtures from the
  recorded text; a safety margin and a minimum room; also recognise "prompt is too long: N tokens > M maximum",
  "exceeds the maximum number of tokens", status 413/422; check after refusesTools.
- H3 a context-limit decision is invisible to match_review (LOST), defect_analyzer, aggregate and rating; the puzzle
  row and the multiplayer seat row carry no count; the breaker logs "bridge failures". Decided until the owner
  rules: a game or puzzle attempt with any context-limit decision is treated by every scorer exactly as a
  bridge-down one (not scored, replayable), under its own reason and count.
- H4 missing tests: a seat-level loopback 400 (exactly one request, "(context-limit)" on the row, count 1,
  bridge-down 0); EffortConditionTest through the constructor; test_run_batch asserts the refusal's own text.
After that: full acceptance, puzzle lines replayed at epoch 108 (`puzzle_baselines.py verify --suite S --record`,
five suites, about 45 minutes, needs a build under runs/harness-acceptance), one review, PR text.

## Not started
- perf/eval-cost-speed review items M1 to M6; LlmSpikeGui.java split (14,000 lines); WORK-PLAN.md rewrite;
  ARCHITECTURE.md split; full-play restrictions (mana payment choice, casts hidden when the test payment fails, loop
  shortcut, concession, best-of-three, pod seats C/D); benchmark design (private held-out split, family-clustered
  puzzle intervals, anchor set); the launcher GUI.

## Facts worth keeping
- A new cloud container keeps only what was pushed. /root/forge is rebuilt at the pin by the environment.
- The 81 instrumented catches that never fired in free play can only be reached by paid games or a wider card pool.
- forge-builtin: 11 of 30 stored lines fail replay at every epoch since 101 (a long-standing state, not a regression).
